import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Stores a precomputed, pruned optimal-play board pool up to the next multiple of 512 tile sum,
 * along with per-board mastery streaks and a backward DP policy that prioritizes unmastered
 * new boards while handling multi-optimal moves and randomized line selection.
 */
public class BoardPool {
    static final int MASTERY_STREAK = 10;
    static final double MIN_POOL_PROB = 1e-20;
    static final double DP_RANDOM_GAMMA = 10.0;
    static final double NONTRIVIAL_RATIO = 0.99;

    final String tableName;
    final boolean playing6561;
    final double spawnRate;
    final double targetProb;
    final double prevProb;
    final long rootCanon;
    final int startLayer;
    final int poolStartLayer;
    final int startEntryLayer;
    final int targetLayer;
    final boolean hasCustomRange;
    final HashMap<Long, BigInteger> lineCounts;

    final int nPoolNodes;
    final long[] poolCanons;
    final int[] poolLayers;
    final double[] poolReaches;
    final int[] startBoardIndices;
    final int[][][] poolMoveChildren;
    final HashMap<Long, Integer> canonToPoolIdx;
    final HashSet<Long> prevPoolCanons;
    final boolean[] isNewBoard;
    final boolean[] isNontrivial;
    final int totalNewBoards;
    final int totalDecisionBoards;
    final int totalNontrivialBoards;
    final int[] streaks;
    final double[] dp;
    final double[] dpCount;

    BoardPool(String tableName, boolean playing6561, double spawnRate, double targetProb, double prevProb,
              long rootCanon, int startLayer, int poolStartLayer, int startEntryLayer, int targetLayer,
              boolean hasCustomRange, HashMap<Long, BigInteger> lineCounts,
              long[] poolCanons, int[] poolLayers, double[] poolReaches, int[] startBoardIndices,
              int[][][] poolMoveChildren, HashMap<Long, Integer> canonToPoolIdx, HashSet<Long> prevPoolCanons,
              boolean[] isNewBoard, boolean[] isNontrivial, int totalNewBoards, int[] streaks) {
        this.tableName = tableName;
        this.playing6561 = playing6561;
        this.spawnRate = spawnRate;
        this.targetProb = targetProb;
        this.prevProb = prevProb;
        this.rootCanon = rootCanon;
        this.startLayer = startLayer;
        this.poolStartLayer = poolStartLayer;
        this.startEntryLayer = startEntryLayer;
        this.targetLayer = targetLayer;
        this.hasCustomRange = hasCustomRange;
        this.lineCounts = lineCounts;
        this.nPoolNodes = poolCanons.length;
        this.poolCanons = poolCanons;
        this.poolLayers = poolLayers;
        this.poolReaches = poolReaches;
        this.startBoardIndices = startBoardIndices;
        this.poolMoveChildren = poolMoveChildren;
        this.canonToPoolIdx = canonToPoolIdx;
        this.prevPoolCanons = prevPoolCanons;
        this.isNewBoard = isNewBoard;
        this.isNontrivial = isNontrivial;
        this.totalNewBoards = totalNewBoards;
        int dec = 0;
        int nt = 0;
        for (int u = 0; u < nPoolNodes; u++) {
            if (poolLayers[u] < targetLayer)
                dec++;
            if (isNontrivial[u])
                nt++;
        }
        this.totalDecisionBoards = dec;
        this.totalNontrivialBoards = nt;
        this.streaks = streaks;
        this.dp = new double[nPoolNodes];
        this.dpCount = new double[nPoolNodes];
    }

    boolean matchesConfig(String tableName, boolean playing6561, double spawnRate,
                          double targetProb, int poolStartLayer, int targetLayer) {
        return this.playing6561 == playing6561
                && this.poolStartLayer == poolStartLayer
                && this.targetLayer == targetLayer
                && Double.compare(this.spawnRate, spawnRate) == 0
                && Double.compare(this.targetProb, targetProb) == 0
                && this.tableName.equals(tableName);
    }

    /**
     * Selects a starting board from startEntryLayer weighted by its reachability importance
     * from the primary root, filtering to boards with unmastered downstream nodes (dp > 0)
     * until all start subtrees are mastered.
     */
    long selectStartBoardCanon() {
        if (startEntryLayer <= startLayer || startBoardIndices.length == 0)
            return rootCanon;

        double totalW = 0.0;
        for (int idx : startBoardIndices) {
            if (dp[idx] > 0.0)
                totalW += Math.max(0.0, poolReaches[idx]);
        }
        boolean useOnlyUnmastered = totalW > 0.0;
        if (!useOnlyUnmastered) {
            for (int idx : startBoardIndices)
                totalW += Math.max(0.0, poolReaches[idx]);
        }

        ThreadLocalRandom rng = ThreadLocalRandom.current();
        if (totalW <= 0.0) {
            int pick = startBoardIndices[rng.nextInt(startBoardIndices.length)];
            return poolCanons[pick];
        }

        double r = rng.nextDouble() * totalW;
        double acc = 0.0;
        int fallback = startBoardIndices[startBoardIndices.length - 1];
        for (int idx : startBoardIndices) {
            if (useOnlyUnmastered && dp[idx] <= 0.0)
                continue;
            fallback = idx;
            acc += Math.max(0.0, poolReaches[idx]);
            if (r <= acc)
                return poolCanons[idx];
        }
        return poolCanons[fallback];
    }

    boolean containsPosition(long canon, int layer) {
        if (rootCanon == canon && startLayer == layer)
            return true;
        return layer < targetLayer && lineCounts.containsKey(canon);
    }

    int getPoolIdx(long canon) {
        Integer idx = canonToPoolIdx.get(canon);
        return idx != null ? idx : -1;
    }

    boolean isTrackedNewBoard(long canon) {
        int idx = getPoolIdx(canon);
        return idx >= 0 && isNewBoard[idx];
    }

    int getMasteredCount() {
        int mastered = 0;
        for (int u = 0; u < nPoolNodes; u++) {
            if (isNewBoard[u] && streaks[u] >= MASTERY_STREAK)
                mastered++;
        }
        return mastered;
    }

    int getNontrivialMasteredCount() {
        int mastered = 0;
        for (int u = 0; u < nPoolNodes; u++) {
            if (isNontrivial[u] && (!isNewBoard[u] || streaks[u] >= MASTERY_STREAK))
                mastered++;
        }
        return mastered;
    }

    int getTotalReps() {
        int reps = 0;
        for (int u = 0; u < nPoolNodes; u++) {
            if (isNewBoard[u])
                reps += Math.min(MASTERY_STREAK, streaks[u]);
        }
        return reps;
    }

    int getRemainingMaxNew(long canon) {
        int idx = getPoolIdx(canon);
        return idx >= 0 ? (int) Math.round(dpCount[idx]) : 0;
    }

    /**
     * Recomputes backward DP values over the pruned pool in reverse topological order.
     * dp[u] weights each unmastered new board by remaining reps (MASTERY_STREAK - streak)
     * and averages over optimal moves so any optimal player choice is handled gracefully.
     */
    void recomputeDp() {
        for (int u = nPoolNodes - 1; u >= 0; u--) {
            boolean unmastered = isNewBoard[u] && streaks[u] < MASTERY_STREAK;
            double w = unmastered ? (MASTERY_STREAK - streaks[u]) : 0.0;
            double wc = unmastered ? 1.0 : 0.0;
            int[][] moves = poolMoveChildren[u];
            if (poolLayers[u] >= targetLayer || moves == null || moves.length == 0) {
                dp[u] = w;
                dpCount[u] = wc;
                continue;
            }
            double sumDp = 0.0;
            double sumDpCount = 0.0;
            int validMoves = 0;
            for (int[] mChildren : moves) {
                if (mChildren.length == 0)
                    continue;
                double bestDp = -1.0;
                double bestDpCount = -1.0;
                for (int cIdx : mChildren) {
                    if (dp[cIdx] > bestDp)
                        bestDp = dp[cIdx];
                    if (dpCount[cIdx] > bestDpCount)
                        bestDpCount = dpCount[cIdx];
                }
                if (bestDp >= 0.0) {
                    sumDp += bestDp;
                    sumDpCount += bestDpCount;
                    validMoves++;
                }
            }
            dp[u] = w + (validMoves > 0 ? sumDp / validMoves : 0.0);
            dpCount[u] = wc + (validMoves > 0 ? sumDpCount / validMoves : 0.0);
        }
    }
}

/**
 * Builds, persists, and samples from the runtime primary {@link BoardPool} for fractional SpawnAlgorithm modes.
 */
class BoardPoolManager {
    private static final String PROGRESS_FILENAME = "pool_progress.txt";

    static boolean hasPrimaryStart = false;
    static long primaryRootCanon = -1L;
    static int primaryStartLayer = -1;
    static BoardPool activePool = null;
    static boolean runCountsForMastery = false;
    static boolean fellBackToLearny = false;
    static int runNewHits = 0;
    static int runNewMistakes = 0;

    static void resetSessionForTest() {
        hasPrimaryStart = false;
        primaryRootCanon = -1L;
        primaryStartLayer = -1;
        activePool = null;
        runCountsForMastery = false;
        fellBackToLearny = false;
        runNewHits = 0;
        runNewMistakes = 0;
    }

    static File getProgressFile() {
        File wDir = new File("").getAbsoluteFile();
        return new File(wDir, PROGRESS_FILENAME);
    }

    static void ensurePool(int[] spaces) {
        if (!Space.poolMode) {
            activePool = null;
            runCountsForMastery = false;
            fellBackToLearny = false;
            return;
        }
        Board3x3 start = new Board3x3(spaces);
        long canon = start.getSmallestSymmetry();
        int startLayer = start.getSum();
        if (startLayer <= 0) {
            runCountsForMastery = false;
            fellBackToLearny = false;
            return;
        }

        if (!hasPrimaryStart) {
            hasPrimaryStart = true;
            primaryRootCanon = canon;
            primaryStartLayer = startLayer;
        }

        int base = Input.playing6561 ? 3 : 2;
        int tileSum = primaryStartLayer * base;
        int nextMultipleSum = ((tileSum / 512) + 1) * 512;
        int lowLayer = (Space.poolLowSum > 0)
                ? Math.max(primaryStartLayer, Space.poolLowSum / base)
                : primaryStartLayer;
        int targetLayer = (Space.poolHighSum > 0)
                ? Math.max(lowLayer + 1, Space.poolHighSum / base)
                : Math.max(lowLayer + 1, nextMultipleSum / base);
        boolean hasCustomRange = (lowLayer > primaryStartLayer) || (Space.poolHighSum > 0);

        if (activePool == null
                || !activePool.matchesConfig(Input.tableName, Input.playing6561, Input.spawnRate,
                        Space.poolProb, lowLayer, targetLayer)) {
            activePool = buildPool(primaryRootCanon, primaryStartLayer, lowLayer, targetLayer, hasCustomRange);
        }

        fellBackToLearny = false;
        runNewHits = 0;
        runNewMistakes = 0;
        boolean isPrimaryRun = (activePool != null
                && canon == primaryRootCanon
                && startLayer == primaryStartLayer);
        runCountsForMastery = isPrimaryRun;

        if (activePool != null) {
            activePool.recomputeDp();
            if (isPrimaryRun && activePool.startEntryLayer > activePool.startLayer) {
                long chosenStartCanon = activePool.selectStartBoardCanon();
                for (int i = 0; i < 9; i++)
                    spaces[i] = (int) ((chosenStartCanon >>> (4 * i)) & 0xFL);
            }
        }
    }

    /**
     * Records optimal/suboptimal human moves on the primary board run, updating mastery streaks
     * and triggering learny fallback on any mistake.
     */
    static void onHumanMove(int[] preMoveSpace, double gradeScore) {
        if (!Space.poolMode || activePool == null)
            return;
        if (gradeScore > 1.1)
            return;

        boolean optimal = gradeScore >= (1.0 - 1e-14);
        if (!optimal) {
            if (runCountsForMastery && !fellBackToLearny) {
                long canon = new Board3x3(preMoveSpace).getSmallestSymmetry();
                int idx = activePool.getPoolIdx(canon);
                if (idx >= 0 && activePool.isNewBoard[idx]) {
                    runNewMistakes++;
                    if (activePool.streaks[idx] != 0) {
                        activePool.streaks[idx] = 0;
                        saveProgress(activePool);
                    }
                }
            }
            fellBackToLearny = true;
            return;
        }

        if (runCountsForMastery && !fellBackToLearny) {
            long canon = new Board3x3(preMoveSpace).getSmallestSymmetry();
            int idx = activePool.getPoolIdx(canon);
            if (idx >= 0 && activePool.isNewBoard[idx]) {
                runNewHits++;
                activePool.streaks[idx]++;
                saveProgress(activePool);
            }
        }
    }

    /**
     * Samples an in-pool spawn on the post-merge board prioritizing unmastered new boards
     * with randomized DP weighting, falling back to uniform-over-lines when dp == 0
     * and returning false (caller falls back to learny) if off-pool or after a mistake.
     */
    static boolean spawnFromPool(int[] space, ArrayList<Integer> empties) {
        BoardPool pool = activePool;
        if (pool == null || empties.isEmpty() || fellBackToLearny)
            return false;

        Board3x3 post = new Board3x3(space);
        if (post.getSum() >= pool.targetLayer)
            return false;

        ArrayList<BigInteger> weights = new ArrayList<>();
        ArrayList<Double> dpVals = new ArrayList<>();
        ArrayList<ArrayList<int[]>> groups = new ArrayList<>();
        HashMap<Long, Integer> groupIdx = new HashMap<>();

        for (int emptyPos : empties) {
            for (int sv = 1; sv <= 2; sv++) {
                long child = post.name | ((long) sv << (4 * emptyPos));
                long childCanon = Board3x3.getSmallestSymmetry(child);
                int poolIdx = pool.getPoolIdx(childCanon);
                if (poolIdx < 0)
                    continue;
                BigInteger lc = pool.lineCounts.get(childCanon);
                if (lc == null || lc.signum() <= 0)
                    continue;

                Integer idx = groupIdx.get(childCanon);
                if (idx == null) {
                    idx = weights.size();
                    groupIdx.put(childCanon, idx);
                    weights.add(lc);
                    dpVals.add(pool.dp[poolIdx]);
                    groups.add(new ArrayList<>());
                }
                groups.get(idx).add(new int[]{emptyPos, sv});
            }
        }

        if (weights.isEmpty())
            return false;

        double maxDp = -1.0;
        for (double v : dpVals) {
            if (v > maxDp)
                maxDp = v;
        }

        boolean allPositiveTied = true;
        if (maxDp > 0.0) {
            for (double v : dpVals) {
                if (v > 0.0 && v < maxDp - 1e-9) {
                    allPositiveTied = false;
                    break;
                }
            }
        }

        ThreadLocalRandom rng = ThreadLocalRandom.current();
        int chosenGroup = -1;

        if (maxDp <= 0.0 || allPositiveTied) {
            BigInteger total = BigInteger.ZERO;
            for (int i = 0; i < weights.size(); i++) {
                if (maxDp <= 0.0 || dpVals.get(i) >= maxDp - 1e-9)
                    total = total.add(weights.get(i));
            }
            BigInteger r;
            int bits = total.bitLength();
            do {
                r = new BigInteger(bits, rng);
            } while (r.compareTo(total) >= 0);

            for (int i = 0; i < weights.size(); i++) {
                if (maxDp > 0.0 && dpVals.get(i) < maxDp - 1e-9)
                    continue;
                BigInteger w = weights.get(i);
                if (r.compareTo(w) < 0) {
                    chosenGroup = i;
                    break;
                }
                r = r.subtract(w);
            }
        } else {
            double totalW = 0.0;
            double[] probs = new double[dpVals.size()];
            for (int i = 0; i < dpVals.size(); i++) {
                double v = dpVals.get(i);
                if (v > 0.0) {
                    probs[i] = Math.pow(v / maxDp, BoardPool.DP_RANDOM_GAMMA);
                    totalW += probs[i];
                }
            }
            double r = rng.nextDouble() * totalW;
            double acc = 0.0;
            for (int i = 0; i < probs.length; i++) {
                if (probs[i] > 0.0) {
                    acc += probs[i];
                    if (r <= acc) {
                        chosenGroup = i;
                        break;
                    }
                }
            }
            if (chosenGroup < 0) {
                for (int i = probs.length - 1; i >= 0; i--) {
                    if (probs[i] > 0.0) {
                        chosenGroup = i;
                        break;
                    }
                }
            }
        }

        if (chosenGroup < 0)
            return false;

        ArrayList<int[]> spawns = groups.get(chosenGroup);
        int[] chosen = spawns.get(rng.nextInt(spawns.size()));
        space[chosen[0]] = chosen[1];
        return true;
    }

    static List<String> getPoolInfoLines(int[] currentSpace) {
        BoardPool pool = activePool;
        if (!Space.poolMode || pool == null)
            return List.of();

        int mastered = pool.getMasteredCount();
        int totalNew = pool.totalNewBoards;
        int left = totalNew - mastered;
        double pctMastered = totalNew > 0 ? 100.0 * mastered / totalNew : 100.0;

        int reps = pool.getTotalReps();
        int maxReps = totalNew * BoardPool.MASTERY_STREAK;
        double pctReps = maxReps > 0 ? 100.0 * reps / maxReps : 100.0;

        Board3x3 cur = new Board3x3(currentSpace);
        long curCanon = cur.getSmallestSymmetry();
        int curLayer = cur.getSum();
        int idx = pool.getPoolIdx(curCanon);
        int maxLeftOnLine = (fellBackToLearny || curLayer >= pool.targetLayer) ? 0 : pool.getRemainingMaxNew(curCanon);

        int totalPool = pool.totalDecisionBoards;
        int overallMastered = (totalPool - totalNew) + mastered;
        int ntTotal = pool.totalNontrivialBoards;
        int ntMastered = pool.getNontrivialMasteredCount();

        int base = pool.playing6561 ? 3 : 2;
        String rangeTag = pool.hasCustomRange
                ? String.format(Locale.US, " [%d-%d]", pool.startEntryLayer * base, pool.targetLayer * base)
                : "";
        String line1 = String.format(Locale.US, "Pool %s%s: %d/%d mastered (%.1f%%) | Left: %d",
                formatProb(pool.targetProb), rangeTag, mastered, totalNew, pctMastered, left);
        String line2 = String.format(Locale.US, "Reps: %d/%d (%.1f%%) | Run new: %d | Max left: %d",
                reps, maxReps, pctReps, runNewHits, maxLeftOnLine);
        String line3;
        if (!runCountsForMastery) {
            line3 = "Status: Practice (paused)";
        } else if (fellBackToLearny) {
            line3 = "Status: Learny fallback";
        } else if (curLayer >= pool.targetLayer) {
            line3 = "Board: Past target";
        } else if (idx >= 0 && pool.isNewBoard[idx]) {
            int st = pool.streaks[idx];
            if (st >= BoardPool.MASTERY_STREAK) {
                line3 = String.format(Locale.US, "Board: NEW (%d/%d*)", st, BoardPool.MASTERY_STREAK);
            } else {
                line3 = String.format(Locale.US, "Board: NEW (%d/%d)", st, BoardPool.MASTERY_STREAK);
            }
        } else if (pool.prevPoolCanons.contains(curCanon)) {
            line3 = "Board: OLD (prev pool)";
        } else {
            line3 = "Board: Off-pool";
        }
        line3 = line3 + String.format(Locale.US, " | Tot: %d/%d | NT: %d/%d",
                overallMastered, totalPool, ntMastered, ntTotal);
        return List.of(line1, line2, line3);
    }

    static String formatProb(double p) {
        if (p <= 0.0)
            return "none";
        String s = Double.toString(p);
        if (s.endsWith(".0"))
            return s.substring(0, s.length() - 2);
        return s;
    }

    private static class SavedProgress {
        double prevProb;
        HashSet<Long> prevPoolCanons = new HashSet<>();
        HashMap<Long, Integer> savedStreaks = new HashMap<>();
    }

    private static SavedProgress tryLoadMatchingProgress(String tableName, boolean playing6561, double spawnRate,
                                                         long rootCanon, int startLayer, int lowLayer,
                                                         int targetLayer, double curProb) {
        File file = getProgressFile();
        if (!file.exists())
            return null;

        try (BufferedReader br = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String version = null;
            String fTable = null;
            String fPlaying = null;
            String fSpawnRate = null;
            String fRoot = null;
            String fStart = null;
            String fLow = null;
            String fTarget = null;
            String fCurProb = null;
            String fPrevProb = null;

            String line;
            int section = 0; // 0=header, 1=prev, 2=cur
            SavedProgress sp = new SavedProgress();
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty())
                    continue;
                if (line.equals("[PREV_POOL]")) {
                    int parsedStart = fStart != null ? Integer.parseInt(fStart) : -1;
                    int parsedLow = fLow != null ? Integer.parseInt(fLow) : parsedStart;
                    if (!"1".equals(version)
                            || !tableName.equals(fTable)
                            || !Boolean.toString(playing6561).equals(fPlaying)
                            || fSpawnRate == null || Math.abs(Double.parseDouble(fSpawnRate) - spawnRate) > 1e-12
                            || fRoot == null || Long.parseLong(fRoot) != rootCanon
                            || fStart == null || parsedStart != startLayer
                            || parsedLow != lowLayer
                            || fTarget == null || Integer.parseInt(fTarget) != targetLayer
                            || fCurProb == null || Math.abs(Double.parseDouble(fCurProb) - curProb) > Math.max(1e-300, Math.abs(curProb) * 1e-12)
                            || fPrevProb == null) {
                        System.out.println("Pool config/algorithm changed; wiping previous pool progress.");
                        return null;
                    }
                    sp.prevProb = Double.parseDouble(fPrevProb);
                    section = 1;
                    continue;
                }
                if (line.equals("[CUR_POOL]")) {
                    section = 2;
                    continue;
                }
                if (section == 0) {
                    int eq = line.indexOf('=');
                    if (eq <= 0)
                        continue;
                    String k = line.substring(0, eq);
                    String v = line.substring(eq + 1);
                    switch (k) {
                        case "version" -> version = v;
                        case "table" -> fTable = v;
                        case "playing6561" -> fPlaying = v;
                        case "spawnRate" -> fSpawnRate = v;
                        case "rootCanon" -> fRoot = v;
                        case "startLayer" -> fStart = v;
                        case "lowLayer" -> fLow = v;
                        case "targetLayer" -> fTarget = v;
                        case "curProb" -> fCurProb = v;
                        case "prevProb" -> fPrevProb = v;
                        default -> {}
                    }
                } else if (section == 1) {
                    sp.prevPoolCanons.add(Long.parseLong(line));
                } else {
                    int spIdx = line.indexOf(' ');
                    if (spIdx > 0) {
                        long c = Long.parseLong(line.substring(0, spIdx));
                        int st = Math.max(0, Integer.parseInt(line.substring(spIdx + 1)));
                        sp.savedStreaks.put(c, st);
                    }
                }
            }
            return section == 2 ? sp : null;
        } catch (Exception e) {
            System.out.println("Could not read pool_progress.txt (" + e.getMessage() + "); rebuilding.");
            return null;
        }
    }

    static void saveProgress(BoardPool pool) {
        File target = getProgressFile();
        File tmp = new File(target.getParentFile(), PROGRESS_FILENAME + ".tmp");
        try (BufferedWriter bw = Files.newBufferedWriter(tmp.toPath(), StandardCharsets.UTF_8)) {
            bw.write("version=1\n");
            bw.write("table=" + pool.tableName + "\n");
            bw.write("playing6561=" + pool.playing6561 + "\n");
            bw.write("spawnRate=" + Double.toString(pool.spawnRate) + "\n");
            bw.write("rootCanon=" + Long.toString(pool.rootCanon) + "\n");
            bw.write("startLayer=" + Integer.toString(pool.startLayer) + "\n");
            bw.write("lowLayer=" + Integer.toString(pool.poolStartLayer) + "\n");
            bw.write("targetLayer=" + Integer.toString(pool.targetLayer) + "\n");
            bw.write("curProb=" + Double.toString(pool.targetProb) + "\n");
            bw.write("prevProb=" + Double.toString(pool.prevProb) + "\n");
            bw.write("[PREV_POOL]\n");
            for (long c : pool.prevPoolCanons) {
                bw.write(Long.toString(c));
                bw.write('\n');
            }
            bw.write("[CUR_POOL]\n");
            for (int u = 0; u < pool.nPoolNodes; u++) {
                bw.write(Long.toString(pool.poolCanons[u]));
                bw.write(' ');
                bw.write(Integer.toString(pool.streaks[u]));
                bw.write('\n');
            }
        } catch (IOException e) {
            System.out.println("Failed to write pool_progress.txt: " + e.getMessage());
            return;
        }

        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e2) {
                System.out.println("Failed to finalize pool_progress.txt: " + e2.getMessage());
            }
        }
    }

    private static class Node {
        int id;
        long canon;
        int layer;
        double reach;
        boolean nontrivial;
        int[] childIds;
        double[] childWeights;
        int[][] moveChildIds;
        long[] childCanons;
        int[] childLayers;
        long[][] moveChildCanons;
        int[][] moveChildLayers;
    }

    private static class BestMoveResult {
        double sr;
        boolean nontrivial;
        long[] canons;
        int[] layers;
        double[] weights;
        long[][] moveCanons;
        int[][] moveLayers;
    }

    private static boolean[] computePrunedMask(Node[] nodesByLayer, double[] sortedReaches, double targetProb,
                                               double maxPossibleStay, int targetLayer, double[] stayOut,
                                               double[] finalStayOut) {
        int nNodes = nodesByLayer.length;
        double effectiveTarget = Math.min(targetProb, maxPossibleStay);
        int lo = 0, hi = nNodes - 1, bestIdx = 0;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            double s = evalStay(nodesByLayer, stayOut, sortedReaches[mid], targetLayer);
            if (s >= effectiveTarget) {
                bestIdx = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        double finalStay = evalStay(nodesByLayer, stayOut, sortedReaches[bestIdx], targetLayer);
        if (finalStayOut != null && finalStayOut.length > 0)
            finalStayOut[0] = finalStay;

        boolean[] reachableInPool = new boolean[nNodes];
        reachableInPool[0] = stayOut[0] > 0.0;
        for (Node nd : nodesByLayer) {
            if (!reachableInPool[nd.id] || nd.layer >= targetLayer || nd.childIds == null)
                continue;
            for (int cid : nd.childIds) {
                if (stayOut[cid] > 0.0)
                    reachableInPool[cid] = true;
            }
        }

        boolean[] inPool = new boolean[nNodes];
        for (int id = 0; id < nNodes; id++)
            inPool[id] = reachableInPool[id] && stayOut[id] > 0.0;
        return inPool;
    }

    private static BoardPool buildPool(long rootCanon, int startLayer, int lowLayer, int targetLayer, boolean hasCustomRange) {
        long t0 = System.currentTimeMillis();
        int sv2Delta = Input.playing6561 ? 3 : 2;
        int maxNeededLayer = Math.min(1024, targetLayer + sv2Delta);

        System.out.printf("Building spawn pool (p=%s) for layer %d -> %d...%n",
                formatProb(Space.poolProb), startLayer, targetLayer);

        long[][] keys = new long[maxNeededLayer + 1][];
        double[][] vals = new double[maxNeededLayer + 1][];
        try {
            loadLayerSlice(Input.tableDir, startLayer + 1, maxNeededLayer, keys, vals);
        } catch (IOException e) {
            System.out.println("Failed to load table slice for pool: " + e.getMessage());
            return null;
        }

        BestMoveResult rootRes = evalBestMove(rootCanon, startLayer, keys, vals, sv2Delta);
        if (rootRes.sr <= 0.0 || rootRes.canons == null || rootRes.canons.length == 0) {
            System.out.println("Start position has 0% table success rate; falling back to learny.");
            return null;
        }

        int threads = Math.min(16, Math.max(1, Runtime.getRuntime().availableProcessors()));
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        try {
            @SuppressWarnings("unchecked")
            HashMap<Long, Node>[] dag = new HashMap[targetLayer + 1];
            for (int i = startLayer; i <= targetLayer; i++)
                dag[i] = new HashMap<>();

            List<Node> allNodes = new ArrayList<>();
            Node root = new Node();
            root.id = 0;
            root.canon = rootCanon;
            root.layer = startLayer;
            root.reach = 1.0;
            dag[startLayer].put(rootCanon, root);
            allNodes.add(root);

            for (int L = startLayer; L < targetLayer; L++) {
                HashMap<Long, Node> curMap = dag[L];
                if (curMap.isEmpty())
                    continue;
                Node[] nodes = curMap.values().toArray(new Node[0]);
                int chunks = Math.min(threads, nodes.length);
                int chunkSize = (nodes.length + chunks - 1) / chunks;
                List<Callable<Void>> tasks = new ArrayList<>(chunks);
                final int curL = L;
                for (int c = 0; c < chunks; c++) {
                    int sIdx = c * chunkSize;
                    int eIdx = Math.min(nodes.length, sIdx + chunkSize);
                    tasks.add(() -> {
                        for (int i = sIdx; i < eIdx; i++) {
                            Node nd = nodes[i];
                            BestMoveResult res = evalBestMove(nd.canon, curL, keys, vals, sv2Delta);
                            nd.childCanons = res.canons;
                            nd.childLayers = res.layers;
                            nd.childWeights = res.weights;
                            nd.moveChildCanons = res.moveCanons;
                            nd.moveChildLayers = res.moveLayers;
                            nd.nontrivial = res.nontrivial;
                        }
                        return null;
                    });
                }
                exec.invokeAll(tasks);

                for (Node nd : nodes) {
                    if (nd.childCanons == null)
                        continue;
                    nd.childIds = new int[nd.childCanons.length];
                    for (int j = 0; j < nd.childCanons.length; j++) {
                        int storeL = Math.min(nd.childLayers[j], targetLayer);
                        Node child = dag[storeL].get(nd.childCanons[j]);
                        if (child == null) {
                            child = new Node();
                            child.id = allNodes.size();
                            child.canon = nd.childCanons[j];
                            child.layer = storeL;
                            dag[storeL].put(nd.childCanons[j], child);
                            allNodes.add(child);
                        }
                        nd.childIds[j] = child.id;
                        child.reach += nd.reach * nd.childWeights[j];
                    }
                    if (nd.moveChildCanons != null) {
                        nd.moveChildIds = new int[nd.moveChildCanons.length][];
                        for (int m = 0; m < nd.moveChildCanons.length; m++) {
                            int len = nd.moveChildCanons[m].length;
                            nd.moveChildIds[m] = new int[len];
                            for (int j = 0; j < len; j++) {
                                int storeL = Math.min(nd.moveChildLayers[m][j], targetLayer);
                                nd.moveChildIds[m][j] = dag[storeL].get(nd.moveChildCanons[m][j]).id;
                            }
                        }
                    }
                    nd.childCanons = null;
                    nd.childLayers = null;
                    nd.moveChildCanons = null;
                    nd.moveChildLayers = null;
                }
            }

            Arrays.fill(keys, null);
            Arrays.fill(vals, null);

            int nNodes = allNodes.size();
            Node[] nodesByLayer = allNodes.toArray(new Node[0]);
            Arrays.sort(nodesByLayer, Comparator.comparingInt(a -> a.layer));

            double[] sortedReaches = new double[nNodes];
            for (int i = 0; i < nNodes; i++)
                sortedReaches[i] = nodesByLayer[i].reach;
            Arrays.sort(sortedReaches);

            double[] stay = new double[nNodes];
            double maxPossibleStay = evalStay(nodesByLayer, stay, 0.0, targetLayer);
            if (maxPossibleStay <= 0.0) {
                System.out.println("Pool reachability is 0; falling back to learny.");
                return null;
            }

            double[] finalStayArr = new double[1];
            boolean[] curInPool = computePrunedMask(nodesByLayer, sortedReaches, Space.poolProb,
                    maxPossibleStay, targetLayer, stay, finalStayArr);
            double finalStay = finalStayArr[0];

            BigInteger[] lines = new BigInteger[nNodes];
            for (int i = nodesByLayer.length - 1; i >= 0; i--) {
                Node nd = nodesByLayer[i];
                if (!curInPool[nd.id])
                    continue;
                if (nd.layer >= targetLayer) {
                    lines[nd.id] = BigInteger.ONE;
                } else if (nd.childIds == null) {
                    lines[nd.id] = BigInteger.ZERO;
                } else {
                    BigInteger sum = BigInteger.ZERO;
                    for (int cid : nd.childIds) {
                        if (curInPool[cid])
                            sum = sum.add(lines[cid]);
                    }
                    lines[nd.id] = sum;
                }
            }

            HashMap<Long, BigInteger> poolNodes = new HashMap<>();
            int startEntryLayer = targetLayer;
            for (Node nd : nodesByLayer) {
                if (curInPool[nd.id] && nd.layer >= lowLayer && nd.layer < targetLayer) {
                    startEntryLayer = nd.layer;
                    break;
                }
            }
            if (startEntryLayer >= targetLayer)
                startEntryLayer = lowLayer;

            boolean[] inRange = new boolean[nNodes];
            if (lowLayer <= startLayer) {
                for (int id = 0; id < nNodes; id++)
                    inRange[id] = curInPool[id];
                startEntryLayer = startLayer;
            } else {
                for (Node nd : nodesByLayer) {
                    if (!curInPool[nd.id])
                        continue;
                    if (nd.layer == startEntryLayer) {
                        inRange[nd.id] = true;
                    }
                    if (inRange[nd.id] && nd.layer < targetLayer && nd.childIds != null) {
                        for (int cid : nd.childIds) {
                            if (curInPool[cid])
                                inRange[cid] = true;
                        }
                    }
                }
            }

            int[] dagIdToPoolIdx = new int[nNodes];
            Arrays.fill(dagIdToPoolIdx, -1);
            int nPoolNodes = 0;
            int nStartBoards = 0;
            for (Node nd : nodesByLayer) {
                if (inRange[nd.id]) {
                    dagIdToPoolIdx[nd.id] = nPoolNodes++;
                    if (nd.layer == startEntryLayer)
                        nStartBoards++;
                    if (lines[nd.id] != null && lines[nd.id].signum() > 0)
                        poolNodes.put(nd.canon, lines[nd.id]);
                }
            }

            SavedProgress loaded = tryLoadMatchingProgress(
                    Input.tableName, Input.playing6561, Input.spawnRate,
                    rootCanon, startLayer, lowLayer, targetLayer, Space.poolProb);

            double prevProb;
            HashSet<Long> prevPoolCanons;
            if (loaded != null) {
                prevProb = loaded.prevProb;
                prevPoolCanons = loaded.prevPoolCanons;
            } else {
                prevProb = (Space.poolProb <= BoardPool.MIN_POOL_PROB * (1.0 + 1e-9))
                        ? 0.0
                        : Math.max(BoardPool.MIN_POOL_PROB, Space.poolProb / 2.0);
                prevPoolCanons = new HashSet<>();
                if (prevProb > 0.0) {
                    double[] prevStay = new double[nNodes];
                    boolean[] prevMask = computePrunedMask(nodesByLayer, sortedReaches, prevProb,
                            maxPossibleStay, targetLayer, prevStay, null);
                    for (int id = 0; id < nNodes; id++) {
                        Node nd = allNodes.get(id);
                        if (prevMask[id] && inRange[id] && nd.layer >= startEntryLayer)
                            prevPoolCanons.add(nd.canon);
                    }
                }
            }

            long[] poolCanons = new long[nPoolNodes];
            int[] poolLayers = new int[nPoolNodes];
            double[] poolReaches = new double[nPoolNodes];
            int[] startBoardIndices = new int[nStartBoards];
            int startBoardPos = 0;
            int[][][] poolMoveChildren = new int[nPoolNodes][][];
            HashMap<Long, Integer> canonToPoolIdx = new HashMap<>(nPoolNodes * 2);
            boolean[] isNewBoard = new boolean[nPoolNodes];
            boolean[] isNontrivial = new boolean[nPoolNodes];
            int[] streaks = new int[nPoolNodes];
            int totalNewBoards = 0;

            for (Node nd : nodesByLayer) {
                int pIdx = dagIdToPoolIdx[nd.id];
                if (pIdx < 0)
                    continue;
                poolCanons[pIdx] = nd.canon;
                poolLayers[pIdx] = nd.layer;
                poolReaches[pIdx] = nd.reach;
                if (nd.layer == startEntryLayer)
                    startBoardIndices[startBoardPos++] = pIdx;
                canonToPoolIdx.put(nd.canon, pIdx);
                isNontrivial[pIdx] = nd.layer < targetLayer && nd.nontrivial;
                boolean isNew = nd.layer < targetLayer && !prevPoolCanons.contains(nd.canon);
                isNewBoard[pIdx] = isNew;
                if (isNew) {
                    totalNewBoards++;
                    if (loaded != null)
                        streaks[pIdx] = loaded.savedStreaks.getOrDefault(nd.canon, 0);
                }

                if (nd.layer < targetLayer && nd.moveChildIds != null) {
                    List<int[]> validMoves = new ArrayList<>(nd.moveChildIds.length);
                    for (int[] mChildren : nd.moveChildIds) {
                        int cnt = 0;
                        for (int cid : mChildren) {
                            if (dagIdToPoolIdx[cid] >= 0)
                                cnt++;
                        }
                        if (cnt > 0) {
                            int[] filtered = new int[cnt];
                            int k = 0;
                            for (int cid : mChildren) {
                                int cPoolIdx = dagIdToPoolIdx[cid];
                                if (cPoolIdx >= 0)
                                    filtered[k++] = cPoolIdx;
                            }
                            validMoves.add(filtered);
                        }
                    }
                    poolMoveChildren[pIdx] = validMoves.toArray(new int[0][]);
                }
            }

            BoardPool built = new BoardPool(
                    Input.tableName, Input.playing6561, Input.spawnRate, Space.poolProb, prevProb,
                    rootCanon, startLayer, lowLayer, startEntryLayer, targetLayer, hasCustomRange, poolNodes,
                    poolCanons, poolLayers, poolReaches, startBoardIndices, poolMoveChildren,
                    canonToPoolIdx, prevPoolCanons, isNewBoard, isNontrivial, totalNewBoards, streaks);
            built.recomputeDp();

            if (loaded == null)
                saveProgress(built);

            System.out.printf("Spawn pool built in %d ms: %d / %d boards (startL=%d..%d, %d starts), %d new (prev=%s), %d/%d mastered, stayProb=%s (target=%s)%n",
                    System.currentTimeMillis() - t0, nPoolNodes, nNodes, startEntryLayer, targetLayer, nStartBoards, totalNewBoards,
                    formatProb(prevProb), built.getMasteredCount(), totalNewBoards,
                    finalStay < 1e-4 ? String.format("%.3e", finalStay) : String.format("%.7f", finalStay),
                    formatProb(Space.poolProb));

            return built;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            exec.shutdown();
        }
    }

    private static double evalStay(Node[] nodesByLayer, double[] stay, double thresh, int targetLayer) {
        for (int i = nodesByLayer.length - 1; i >= 0; i--) {
            Node nd = nodesByLayer[i];
            if (nd.reach < thresh) {
                stay[nd.id] = 0.0;
            } else if (nd.layer >= targetLayer) {
                stay[nd.id] = 1.0;
            } else if (nd.moveChildIds == null || nd.moveChildIds.length == 0 || nd.childIds == null) {
                stay[nd.id] = 0.0;
            } else {
                boolean allMovesAlive = true;
                for (int[] mc : nd.moveChildIds) {
                    boolean anyAlive = false;
                    for (int cid : mc) {
                        if (stay[cid] > 0.0) {
                            anyAlive = true;
                            break;
                        }
                    }
                    if (!anyAlive) {
                        allMovesAlive = false;
                        break;
                    }
                }
                if (!allMovesAlive) {
                    stay[nd.id] = 0.0;
                    continue;
                }
                double s = 0.0;
                for (int j = 0; j < nd.childIds.length; j++) {
                    double cs = stay[nd.childIds[j]];
                    if (cs > 0.0)
                        s += nd.childWeights[j] * cs;
                }
                stay[nd.id] = s;
            }
        }
        return stay[0];
    }

    private static void loadLayerSlice(File tableDir, int minL, int maxL, long[][] keys, double[][] vals) throws IOException {
        if (tableDir == null)
            return;
        for (int l = minL; l <= maxL; l++) {
            Path p = tableDir.toPath().resolve(l + ".txt");
            if (!Files.exists(p))
                continue;
            byte[] raw = Files.readAllBytes(p);
            int n = raw.length / 16;
            long[] k = new long[n];
            double[] v = new double[n];
            ByteBuffer bb = ByteBuffer.wrap(raw);
            for (int i = 0; i < n; i++) {
                k[i] = bb.getLong();
                v[i] = bb.getDouble();
            }
            keys[l] = k;
            vals[l] = v;
        }
    }

    private static double lookup(long[][] keys, double[][] vals, int layer, long canon) {
        if (layer < 0 || layer >= keys.length)
            return 0.0;
        long[] k = keys[layer];
        if (k == null)
            return 0.0;
        int idx = Arrays.binarySearch(k, canon);
        return idx >= 0 ? vals[layer][idx] : 0.0;
    }

    private static BestMoveResult evalBestMove(long canon, int layer, long[][] keys, double[][] vals, int sv2Delta) {
        BestMoveResult res = new BestMoveResult();
        double[] mvRates = new double[4];
        double bestSr = 0.0;
        for (int mv = 0; mv < 4; mv++) {
            long merged = Board3x3.merge(canon, mv);
            if (merged == canon)
                continue;
            int zc = Board3x3.getZeroCt(merged);
            double mvRate = 0.0;
            for (int sv = 1; sv <= 2; sv++) {
                double factor = (sv == 1 ? (1.0 - Input.spawnRate) : Input.spawnRate) / zc;
                int nl = layer + (sv == 1 ? 1 : sv2Delta);
                for (int place = 0; place < 9; place++) {
                    if ((merged & (0b1111L << (4 * place))) == 0) {
                        mvRate += factor * lookup(keys, vals, nl,
                                Board3x3.getSmallestSymmetry(merged | ((long) sv << (4 * place))));
                    }
                }
            }
            mvRates[mv] = mvRate;
            if (mvRate > bestSr)
                bestSr = mvRate;
        }
        res.sr = bestSr;
        if (bestSr <= 0.0)
            return res;

        double optThreshold = bestSr * (1.0 - 1e-14);
        int optCount = 0;
        double bestSuboptSr = 0.0;
        for (int mv = 0; mv < 4; mv++) {
            if (mvRates[mv] >= optThreshold) {
                optCount++;
            } else if (mvRates[mv] > bestSuboptSr) {
                bestSuboptSr = mvRates[mv];
            }
        }
        res.nontrivial = bestSuboptSr > bestSr * BoardPool.NONTRIVIAL_RATIO;

        res.moveCanons = new long[optCount][];
        res.moveLayers = new int[optCount][];
        int mIdx = 0;

        HashMap<Long, Double> map1 = new HashMap<>();
        HashMap<Long, Double> map2 = new HashMap<>();
        for (int mv = 0; mv < 4; mv++) {
            if (mvRates[mv] < optThreshold)
                continue;
            long merged = Board3x3.merge(canon, mv);
            int zc = Board3x3.getZeroCt(merged);
            double mvSr = mvRates[mv];

            HashSet<Long> m1 = new HashSet<>();
            HashSet<Long> m2 = new HashSet<>();

            for (int sv = 1; sv <= 2; sv++) {
                double p = (sv == 1 ? (1.0 - Input.spawnRate) : Input.spawnRate) / zc;
                int nl = layer + (sv == 1 ? 1 : sv2Delta);
                HashMap<Long, Double> m = (sv == 1) ? map1 : map2;
                HashSet<Long> ms = (sv == 1) ? m1 : m2;
                for (int place = 0; place < 9; place++) {
                    if ((merged & (0b1111L << (4 * place))) == 0) {
                        long childCanon = Board3x3.getSmallestSymmetry(merged | ((long) sv << (4 * place)));
                        double childSr = lookup(keys, vals, nl, childCanon);
                        if (childSr > 0.0) {
                            m.merge(childCanon, (p * childSr / mvSr) / optCount, Double::sum);
                            ms.add(childCanon);
                        }
                    }
                }
            }

            int mSz = m1.size() + m2.size();
            res.moveCanons[mIdx] = new long[mSz];
            res.moveLayers[mIdx] = new int[mSz];
            int k = 0;
            for (long c : m1) {
                res.moveCanons[mIdx][k] = c;
                res.moveLayers[mIdx][k] = layer + 1;
                k++;
            }
            for (long c : m2) {
                res.moveCanons[mIdx][k] = c;
                res.moveLayers[mIdx][k] = layer + sv2Delta;
                k++;
            }
            mIdx++;
        }
        int sz = map1.size() + map2.size();
        res.canons = new long[sz];
        res.layers = new int[sz];
        res.weights = new double[sz];
        int idx = 0;
        for (var e : map1.entrySet()) {
            res.canons[idx] = e.getKey();
            res.layers[idx] = layer + 1;
            res.weights[idx] = e.getValue();
            idx++;
        }
        for (var e : map2.entrySet()) {
            res.canons[idx] = e.getKey();
            res.layers[idx] = layer + sv2Delta;
            res.weights[idx] = e.getValue();
            idx++;
        }
        return res;
    }
}
