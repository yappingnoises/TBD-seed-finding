package com.clo;

import dev.xpple.cubiomes.Cubiomes;
import dev.xpple.cubiomes.CubiomesInit;
import dev.xpple.cubiomes.Generator;
import dev.xpple.cubiomes.Pos;
import dev.xpple.cubiomes.Range;
import dev.xpple.cubiomes.StructureConfig;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

public final class MinecraftSeedFinder implements AutoCloseable {
    private static final int DETAIL_SCALE = 16;
    private static final int COARSE_SCALE = 64;
    private static final int COARSE_PREFILTER_SAFETY_MARGIN_BLOCKS = COARSE_SCALE * 4;
    private static final int SURFACE_Y = 64;
    private static final int OCEAN_BARRIER_MIN_CELLS = 16;
    private static final long DEFAULT_PROGRESS_INTERVAL = 1_000;

    private final Arena arena = Arena.ofConfined();
    private final MemorySegment generator = Generator.allocate(arena);
    private final MemorySegment coarseCache;
    private final MemorySegment surfaceCache;
    private final MemorySegment caveCache;
    private final MemorySegment coarseRange = Range.allocate(arena);
    private final MemorySegment surfaceRange = Range.allocate(arena);
    private final MemorySegment caveRange = Range.allocate(arena);
    private final MemorySegment structurePosition = Pos.allocate(arena);
    private final MemorySegment ancientCityConfig = StructureConfig.allocate(arena);
    private final int[][] targetIndexesByBiome = new int[256][];
    private final int[] targetX;
    private final int[] targetZ;
    private final long[] targetDistanceSquared;
    private final int[] woodTargetIndexes;
    private final boolean[] oceanBiomes = new boolean[256];
    private final byte[] visited;
    private final int[] queue;
    private final List<BiomeTarget> surfaceTargets;
    private final List<BiomeTarget> woodTargets;
    private final List<BiomeTarget> recentSurfaceTargets;
    private final int ancientCityRegionSizeBlocks;
    private final boolean useCoarsePrefilter;
    private final int coarseGridCapacity;
    private final int surfaceGridCapacity;
    private final int caveGridCapacity;
    private final int dappledForestTargetIndex;
    private final int desertTargetIndex;
    private final int mushroomIslandTargetIndex;
    private final Set<Integer> badlandsBiomeIds;

    public MinecraftSeedFinder(boolean fineScan) {
        this(fineScan, true);
    }

    private MinecraftSeedFinder(boolean fineScan, boolean loadNativeLibrary) {
        useCoarsePrefilter = !fineScan;
        if (loadNativeLibrary) {
            CubiomesInit.load();
        }
        int version = Cubiomes.MC_26_3();
        Cubiomes.setupGenerator(generator, version, 0);

        badlandsBiomeIds = biomeIdSet(
                Cubiomes.badlands(),
                Cubiomes.wooded_badlands(),
                Cubiomes.eroded_badlands(),
                Cubiomes.badlands_plateau(),
                Cubiomes.wooded_badlands_plateau(),
                Cubiomes.modified_badlands_plateau(),
                Cubiomes.modified_wooded_badlands_plateau()
        );
        woodTargets = createWoodTargets();
        recentSurfaceTargets = createRecentSurfaceTargets();
        surfaceTargets = createSurfaceTargets();
        targetX = new int[surfaceTargets.size()];
        targetZ = new int[surfaceTargets.size()];
        targetDistanceSquared = new long[surfaceTargets.size()];
        Map<String, Integer> targetIndexes = new HashMap<>();
        for (int i = 0; i < surfaceTargets.size(); i++) {
            targetIndexes.put(surfaceTargets.get(i).name, i);
        }
        woodTargetIndexes = woodTargets.stream()
                .mapToInt(target -> targetIndexes.get(target.name))
                .toArray();
        dappledForestTargetIndex = targetIndexes.get("dappled forest");
        desertTargetIndex = targetIndexes.get("desert");
        mushroomIslandTargetIndex = targetIndexes.get("mushroom fields");
        indexTargetsByBiome();

        for (int biomeId = 0; biomeId < oceanBiomes.length; biomeId++) {
            oceanBiomes[biomeId] = Cubiomes.isOceanic(biomeId) != 0;
        }

        coarseGridCapacity = useCoarsePrefilter
                ? maximumGridSide(
                        SeedSearchRequirements.OCEAN_AVOIDANCE_RADIUS_BLOCKS + COARSE_SCALE,
                        COARSE_SCALE)
                : 0;
        surfaceGridCapacity = maximumGridSide(
                SeedSearchRequirements.OCEAN_AVOIDANCE_RADIUS_BLOCKS, DETAIL_SCALE);
        caveGridCapacity = maximumGridSide(
                SeedSearchRequirements.RECENT_BIOME_PREFERRED_DISTANCE_BLOCKS, DETAIL_SCALE);
        visited = new byte[surfaceGridCapacity * surfaceGridCapacity];
        queue = new int[visited.length];
        coarseCache = useCoarsePrefilter
                ? allocateBiomeCache(coarseGridCapacity, 1, coarseGridCapacity, COARSE_SCALE)
                : MemorySegment.NULL;
        surfaceCache = allocateBiomeCache(surfaceGridCapacity, 1, surfaceGridCapacity, DETAIL_SCALE);
        caveCache = allocateBiomeCache(
                caveGridCapacity,
                caveScanLevelCount(),
                caveGridCapacity,
                DETAIL_SCALE
        );

        if (Cubiomes.getStructureConfig(
                Cubiomes.Ancient_City(), version, ancientCityConfig) == 0) {
            throw new IllegalStateException(
                    "Cubiomes does not provide an Ancient City configuration for Minecraft "
                            + SeedSearchRequirements.TARGET_MINECRAFT_VERSION);
        }

        int regionSizeChunks = Byte.toUnsignedInt(
                StructureConfig.regionSize(ancientCityConfig));
        if (regionSizeChunks == 0) {
            throw new IllegalStateException("Cubiomes returned an invalid Ancient City region size");
        }
        ancientCityRegionSizeBlocks = regionSizeChunks * 16;
    }

    public long search(long seedStartInclusive, long seedEndExclusive, int resultLimit)
            throws IOException {
        return search(seedStartInclusive, seedEndExclusive, resultLimit, 1);
    }

    public long search(
            long seedStartInclusive,
            long seedEndExclusive,
            int resultLimit,
            int requestedThreads
    ) throws IOException {
        return search(seedStartInclusive, seedEndExclusive, resultLimit,
                requestedThreads, Path.of("seeds.txt"));
    }

    public long search(
            long seedStartInclusive,
            long seedEndExclusive,
            int resultLimit,
            int requestedThreads,
            Path outputFile
    ) throws IOException {
        if (seedStartInclusive >= seedEndExclusive) {
            throw new IllegalArgumentException("The end seed must be greater than the start seed.");
        }
        if (resultLimit < 1) {
            throw new IllegalArgumentException("The result limit must be at least one.");
        }
        if (requestedThreads < 1) {
            throw new IllegalArgumentException("The thread count must be at least one.");
        }

        System.out.println("Searching Minecraft " + SeedSearchRequirements.TARGET_MINECRAFT_VERSION
                + " seeds [" + seedStartInclusive + ", " + seedEndExclusive + ").");
        System.out.println(SeedSearchRequirements.describe());
        BigInteger seedCount = BigInteger.valueOf(seedEndExclusive)
                .subtract(BigInteger.valueOf(seedStartInclusive));
        int threadCount = Math.min(requestedThreads,
                seedCount.min(BigInteger.valueOf(Integer.MAX_VALUE)).intValueExact());
        int availableProcessors = Math.max(1, Runtime.getRuntime().availableProcessors());
        if (threadCount > availableProcessors) {
            throw new IllegalArgumentException("Thread count " + threadCount
                    + " exceeds the " + availableProcessors + " available processors.");
        }
        System.out.printf("Using %d worker thread%s.%n",
                threadCount, threadCount == 1 ? "" : "s");

        SearchProgress progress = new SearchProgress();
        Comparator<Match> qualityOrder = Comparator.comparingInt(Match::score)
                .thenComparing((left, right) -> Long.compare(right.seed, left.seed));
        System.out.println("Writing every matching seed to " + outputFile.toAbsolutePath());

        try (BufferedWriter output = Files.newBufferedWriter(outputFile, StandardCharsets.UTF_8)) {
            List<SearchBatch> batches = searchPartitions(
                    seedStartInclusive, seedEndExclusive, resultLimit, threadCount,
                    qualityOrder, progress, output);

            PriorityQueue<Match> bestMatches = new PriorityQueue<>(qualityOrder);
            for (SearchBatch batch : batches) {
                for (Match match : batch.matches) {
                    if (bestMatches.size() < resultLimit) {
                        bestMatches.add(match);
                    } else if (qualityOrder.compare(match, bestMatches.element()) > 0) {
                        bestMatches.remove();
                        bestMatches.add(match);
                    }
                }
            }

            List<Match> orderedMatches = new ArrayList<>(bestMatches);
            orderedMatches.sort(Comparator.comparingInt(Match::score).reversed()
                    .thenComparingLong(Match::seed));
            for (Match match : orderedMatches) {
                printResult(match.seed, match.result, match.score);
            }

            double seconds = (System.nanoTime() - progress.startTime) / 1_000_000_000.0;
            System.out.printf("Finished: %,d seeds tested in %.1f seconds; %,d matches saved to %s; "
                            + "showing top %d%n",
                    progress.tested.get(), seconds, progress.matches.get(),
                    outputFile.toAbsolutePath(), orderedMatches.size());
            return progress.matches.get();
        }
    }

    private List<SearchBatch> searchPartitions(
            long seedStartInclusive,
            long seedEndExclusive,
            int resultLimit,
            int threadCount,
            Comparator<Match> qualityOrder,
            SearchProgress progress,
            BufferedWriter output
    ) throws IOException {
        if (threadCount == 1) {
            return List.of(searchRange(seedStartInclusive, seedEndExclusive,
                    resultLimit, qualityOrder, progress, output));
        }

        ExecutorService executor = Executors.newFixedThreadPool(threadCount - 1);
        List<Future<SearchBatch>> futures = new ArrayList<>(threadCount - 1);
        List<SearchBatch> batches = new ArrayList<>(threadCount);
        try {
            for (int worker = 1; worker < threadCount; worker++) {
                long workerStart = partitionBoundary(
                        seedStartInclusive, seedEndExclusive, worker, threadCount);
                long workerEnd = partitionBoundary(
                        seedStartInclusive, seedEndExclusive, worker + 1, threadCount);
                futures.add(executor.submit(() -> {
                    try (MinecraftSeedFinder finder =
                                 new MinecraftSeedFinder(!useCoarsePrefilter, false)) {
                        return finder.searchRange(
                                workerStart, workerEnd, resultLimit, qualityOrder, progress, output);
                    }
                }));
            }

            long firstWorkerEnd = partitionBoundary(
                    seedStartInclusive, seedEndExclusive, 1, threadCount);
            batches.add(searchRange(seedStartInclusive, firstWorkerEnd,
                    resultLimit, qualityOrder, progress, output));
            for (Future<SearchBatch> future : futures) {
                batches.add(future.get());
            }
            return batches;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Seed search was interrupted.", exception);
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof IOException ioException) {
                throw ioException;
            }
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("A seed-search worker failed.", cause);
        } finally {
            executor.shutdownNow();
        }
    }

    public void analyzeSeed(long seed) {
        Cubiomes.applySeed(generator, Cubiomes.DIM_OVERWORLD(), seed);
        try (Arena seedArena = Arena.ofConfined()) {
            MemorySegment spawn = Cubiomes.getSpawn(seedArena, generator);
            int spawnX = Pos.x(spawn);
            int spawnZ = Pos.z(spawn);
            int spawnBiome = Cubiomes.getBiomeAt(
                    generator, 1, spawnX, SURFACE_Y, spawnZ);
            Grid grid = generateGrid(
                    spawnX, spawnZ, DETAIL_SCALE, surfaceCache, surfaceRange);

            System.out.printf("Seed %d spawn: (%d, %d), biome id %d%n",
                    seed, spawnX, spawnZ, spawnBiome);
            printBiomeRegions("desert", Set.of(Cubiomes.desert()), grid, spawnX, spawnZ);
            printBiomeRegions("badlands", biomeIdSet(
                    Cubiomes.badlands(),
                    Cubiomes.wooded_badlands(),
                    Cubiomes.eroded_badlands(),
                    Cubiomes.badlands_plateau(),
                    Cubiomes.wooded_badlands_plateau(),
                    Cubiomes.modified_badlands_plateau(),
                    Cubiomes.modified_wooded_badlands_plateau()
            ), grid, spawnX, spawnZ);
            printBiomeRegions("mushroom fields", Set.of(Cubiomes.mushroom_fields()),
                    grid, spawnX, spawnZ);
        }
    }

    private static Set<Integer> biomeIdSet(int... biomeIds) {
        Set<Integer> uniqueBiomeIds = new HashSet<>();
        for (int biomeId : biomeIds) {
            uniqueBiomeIds.add(biomeId);
        }
        return Set.copyOf(uniqueBiomeIds);
    }

    private void printBiomeRegions(
            String name,
            Set<Integer> biomeIds,
            Grid grid,
            int centerX,
            int centerZ
    ) {
        List<BiomeRegion> regions = findBiomeRegions(grid, biomeIds, centerX, centerZ);
        System.out.printf("  %s: %d connected region(s)%n", name, regions.size());
        printRegionList("nearest", regions, Comparator.comparingLong(region ->
                squaredDistance(region.nearestPoint.x, region.nearestPoint.z, centerX, centerZ)),
                centerX, centerZ);
        printRegionList("largest", regions,
                Comparator.comparingInt(BiomeRegion::sampleCount).reversed(), centerX, centerZ);
    }

    private void printRegionList(
            String label,
            List<BiomeRegion> regions,
            Comparator<BiomeRegion> order,
            int centerX,
            int centerZ
    ) {
        List<BiomeRegion> ordered = regions.stream().sorted(order).limit(5).toList();
        if (ordered.isEmpty()) {
            System.out.printf("    %s: none%n", label);
            return;
        }
        System.out.printf("    %s:%n", label);
        for (BiomeRegion region : ordered) {
            double distance = Math.sqrt(squaredDistance(
                    region.nearestPoint.x, region.nearestPoint.z, centerX, centerZ));
            System.out.printf("      %s (%d samples, %.0f blocks away)%n",
                    region.nearestPoint, region.sampleCount, distance);
        }
    }

    private List<BiomeRegion> findBiomeRegions(
            Grid grid,
            Set<Integer> biomeIds,
            int centerX,
            int centerZ
    ) {
        Arrays.fill(visited, (byte) 0);
        int gridSize = grid.width * grid.depth;
        long scanRadiusSquared = (long) SeedSearchRequirements.OCEAN_AVOIDANCE_RADIUS_BLOCKS
                * SeedSearchRequirements.OCEAN_AVOIDANCE_RADIUS_BLOCKS;
        List<BiomeRegion> regions = new ArrayList<>();

        for (int index = 0; index < gridSize; index++) {
            int startX = index % grid.width;
            int startZ = index / grid.width;
            int startBlockX = (grid.startScaleX + startX) * grid.scale + grid.scale / 2;
            int startBlockZ = (grid.startScaleZ + startZ) * grid.scale + grid.scale / 2;
            if (visited[index] != 0
                    || !biomeIds.contains(gridBiomeAtIndex(grid, index))
                    || squaredDistance(startBlockX, startBlockZ, centerX, centerZ)
                            > scanRadiusSquared) {
                visited[index] = 1;
                continue;
            }

            int head = 0;
            int tail = 0;
            queue[tail++] = index;
            visited[index] = 1;
            Point nearestPoint = null;
            long nearestDistance = Long.MAX_VALUE;
            while (head < tail) {
                int current = queue[head++];
                int x = current % grid.width;
                int z = current / grid.width;
                int blockX = (grid.startScaleX + x) * grid.scale + grid.scale / 2;
                int blockZ = (grid.startScaleZ + z) * grid.scale + grid.scale / 2;
                long distanceSquared = squaredDistance(blockX, blockZ, centerX, centerZ);
                if (distanceSquared < nearestDistance) {
                    nearestDistance = distanceSquared;
                    nearestPoint = new Point(blockX, blockZ);
                }

                tail = enqueueBiomeRegionNeighbor(
                        grid, biomeIds, current - 1, x > 0, centerX, centerZ,
                        scanRadiusSquared, tail);
                tail = enqueueBiomeRegionNeighbor(
                        grid, biomeIds, current + 1, x + 1 < grid.width, centerX, centerZ,
                        scanRadiusSquared, tail);
                tail = enqueueBiomeRegionNeighbor(
                        grid, biomeIds, current - grid.width, z > 0, centerX, centerZ,
                        scanRadiusSquared, tail);
                tail = enqueueBiomeRegionNeighbor(
                        grid, biomeIds, current + grid.width, z + 1 < grid.depth,
                        centerX, centerZ, scanRadiusSquared, tail);
            }
            regions.add(new BiomeRegion(nearestPoint, tail));
        }
        return regions;
    }

    private int enqueueBiomeRegionNeighbor(
            Grid grid,
            Set<Integer> biomeIds,
            int index,
            boolean inBounds,
            int centerX,
            int centerZ,
            long scanRadiusSquared,
            int tail
    ) {
        if (!inBounds || visited[index] != 0) {
            return tail;
        }
        int x = index % grid.width;
        int z = index / grid.width;
        int blockX = (grid.startScaleX + x) * grid.scale + grid.scale / 2;
        int blockZ = (grid.startScaleZ + z) * grid.scale + grid.scale / 2;
        if (squaredDistance(blockX, blockZ, centerX, centerZ) <= scanRadiusSquared
                && biomeIds.contains(gridBiomeAtIndex(grid, index))) {
            visited[index] = 1;
            queue[tail++] = index;
        }
        return tail;
    }

    private SearchBatch searchRange(
            long seedStartInclusive,
            long seedEndExclusive,
            int resultLimit,
            Comparator<Match> qualityOrder,
            SearchProgress progress,
            BufferedWriter output
    ) throws IOException {
        PriorityQueue<Match> bestMatches = new PriorityQueue<>(qualityOrder);
        for (long seed = seedStartInclusive; seed < seedEndExclusive; seed++) {
            SearchResult result = checkSeed(seed);
            progress.record(result != null);
            if (result != null) {
                writeSeed(output, seed);
                Match match = new Match(seed, result, score(result));
                if (bestMatches.size() < resultLimit) {
                    bestMatches.add(match);
                } else if (qualityOrder.compare(match, bestMatches.element()) > 0) {
                    bestMatches.remove();
                    bestMatches.add(match);
                }
            }
        }
        return new SearchBatch(new ArrayList<>(bestMatches));
    }

    private static void writeSeed(BufferedWriter output, long seed) throws IOException {
        synchronized (output) {
            output.write(Long.toString(seed));
            output.newLine();
            output.flush();
        }
    }

    private static long partitionBoundary(
            long seedStartInclusive,
            long seedEndExclusive,
            int partition,
            int partitionCount
    ) {
        BigInteger start = BigInteger.valueOf(seedStartInclusive);
        BigInteger span = BigInteger.valueOf(seedEndExclusive).subtract(start);
        return start.add(span.multiply(BigInteger.valueOf(partition))
                .divide(BigInteger.valueOf(partitionCount))).longValueExact();
    }

    private SearchResult checkSeed(long seed) {
        Cubiomes.applySeed(generator, Cubiomes.DIM_OVERWORLD(), seed);
        try (Arena seedArena = Arena.ofConfined()) {
            MemorySegment spawn = Cubiomes.getSpawn(seedArena, generator);
            int spawnX = Pos.x(spawn);
            int spawnZ = Pos.z(spawn);
            int spawnBiome = Cubiomes.getBiomeAt(
                    generator, 1, spawnX, SURFACE_Y, spawnZ);
            if (!isSuitableSpawnBiome(spawnBiome)) {
                return null;
            }

            if (useCoarsePrefilter) {
                Grid coarseGrid = generateGrid(
                        spawnX, spawnZ, COARSE_SCALE, coarseCache, coarseRange);
                scanTargetBiomes(coarseGrid, spawnX, spawnZ);
                if (!containsAllWoodTargets()
                        || !hasTargetBiome(desertTargetIndex)
                        || !hasTargetWithinDistance(
                                dappledForestTargetIndex,
                                SeedSearchRequirements.DAPPLED_FOREST_MAX_DISTANCE_BLOCKS
                                        + COARSE_PREFILTER_SAFETY_MARGIN_BLOCKS)
                        || !hasTargetWithinDistance(
                                mushroomIslandTargetIndex,
                                SeedSearchRequirements.MUSHROOM_ISLAND_MAX_DISTANCE_BLOCKS
                                        + COARSE_PREFILTER_SAFETY_MARGIN_BLOCKS)) {
                    return null;
                }
            }

            Grid grid = generateGrid(
                    spawnX, spawnZ, DETAIL_SCALE, surfaceCache, surfaceRange);
            scanTargetBiomes(grid, spawnX, spawnZ);
            long dappledForestRadiusSquared =
                    (long) SeedSearchRequirements.DAPPLED_FOREST_MAX_DISTANCE_BLOCKS
                            * SeedSearchRequirements.DAPPLED_FOREST_MAX_DISTANCE_BLOCKS;
            if (!containsAllWoodTargets()
                    || !hasTargetBiome(desertTargetIndex)
                    || targetDistanceSquared[dappledForestTargetIndex] > dappledForestRadiusSquared
                    || hasFrozenOceanWithinRadius(grid, spawnX, spawnZ)) {
                return null;
            }
            Map<String, Point> surfaceBiomes = collectTargetBiomes();

            BiomeRegion mushroomIsland = findNearbyBiomeRegion(
                    grid,
                    Cubiomes.mushroom_fields(),
                    SeedSearchRequirements.MUSHROOM_ISLAND_MAX_DISTANCE_BLOCKS,
                    SeedSearchRequirements.MUSHROOM_ISLAND_MIN_SAMPLES,
                    spawnX,
                    spawnZ
            );
            if (mushroomIsland == null || hasOceanBarrier(grid, spawnX, spawnZ)) {
                return null;
            }
            BiomeRegion dappledForest = findNearbyBiomeRegion(
                    grid,
                    Cubiomes.dappled_forest(),
                    SeedSearchRequirements.DAPPLED_FOREST_MAX_DISTANCE_BLOCKS,
                    SeedSearchRequirements.DAPPLED_FOREST_MIN_CHUNKS,
                    spawnX,
                    spawnZ
            );
            if (dappledForest == null) {
                return null;
            }
            BiomeRegion desert = findNearbyBiomeRegion(
                    grid,
                    Cubiomes.desert(),
                    SeedSearchRequirements.DESERT_MAX_DISTANCE_BLOCKS,
                    SeedSearchRequirements.DESERT_MIN_SAMPLES,
                    spawnX,
                    spawnZ
            );
            if (desert == null) {
                return null;
            }

            Point ancientCity = findAncientCity(seed, spawnX, spawnZ);
            Point sulfurCave = findSulfurCave(spawnX, spawnZ);
            return new SearchResult(
                    new Point(spawnX, spawnZ),
                    spawnBiome,
                    surfaceBiomes,
                    mushroomIsland,
                    dappledForest,
                    desert,
                    ancientCity,
                    sulfurCave
            );
        }
    }

    private Grid generateGrid(
            int centerX,
            int centerZ,
            int scale,
            MemorySegment cache,
            MemorySegment range
    ) {
        int radius = SeedSearchRequirements.OCEAN_AVOIDANCE_RADIUS_BLOCKS
                + (scale > DETAIL_SCALE ? scale : 0);
        int startScaleX = Math.floorDiv(centerX - radius, scale);
        int startScaleZ = Math.floorDiv(centerZ - radius, scale);
        int endScaleX = Math.floorDiv(centerX + radius, scale);
        int endScaleZ = Math.floorDiv(centerZ + radius, scale);
        int width = endScaleX - startScaleX + 1;
        int depth = endScaleZ - startScaleZ + 1;

        setRange(range, scale, startScaleX, startScaleZ, width, depth, SURFACE_Y / 4, 1);
        generateBiomes(generator, cache, range, width, 1, depth);
        return new Grid(cache, startScaleX, startScaleZ, width, depth, scale);
    }

    private boolean hasFrozenOceanWithinRadius(Grid grid, int centerX, int centerZ) {
        long radiusSquared = (long) SeedSearchRequirements.FROZEN_OCEAN_AVOIDANCE_RADIUS_BLOCKS
                * SeedSearchRequirements.FROZEN_OCEAN_AVOIDANCE_RADIUS_BLOCKS;
        int frozenOcean = Cubiomes.frozen_ocean();
        int deepFrozenOcean = Cubiomes.deep_frozen_ocean();

        for (int z = 0; z < grid.depth; z++) {
            int blockZ = (grid.startScaleZ + z) * grid.scale + grid.scale / 2;
            for (int x = 0; x < grid.width; x++) {
                int blockX = (grid.startScaleX + x) * grid.scale + grid.scale / 2;
                if (squaredDistance(blockX, blockZ, centerX, centerZ) <= radiusSquared) {
                    int biomeId = grid.biomeAt(x, z, 0);
                    if (biomeId == frozenOcean || biomeId == deepFrozenOcean) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void scanTargetBiomes(Grid grid, int centerX, int centerZ) {
        Arrays.fill(targetDistanceSquared, Long.MAX_VALUE);
        int searchRadius = SeedSearchRequirements.OCEAN_AVOIDANCE_RADIUS_BLOCKS
                + (grid.scale > DETAIL_SCALE ? grid.scale : 0);
        long searchRadiusSquared = (long) searchRadius * searchRadius;

        for (int z = 0; z < grid.depth; z++) {
            int blockZ = (grid.startScaleZ + z) * grid.scale + grid.scale / 2;
            for (int x = 0; x < grid.width; x++) {
                int blockX = (grid.startScaleX + x) * grid.scale + grid.scale / 2;
                long distanceSquared = squaredDistance(blockX, blockZ, centerX, centerZ);
                if (distanceSquared > searchRadiusSquared) {
                    continue;
                }
                int biomeId = grid.biomeAt(x, z, 0);
                if (biomeId < 0 || biomeId >= targetIndexesByBiome.length) {
                    continue;
                }

                int[] targetIndexes = targetIndexesByBiome[biomeId];
                if (targetIndexes == null) {
                    continue;
                }
                for (int targetIndex : targetIndexes) {
                    BiomeTarget target = surfaceTargets.get(targetIndex);
                    int targetRadius = target.maxDistanceBlocks
                            + (grid.scale > DETAIL_SCALE ? grid.scale : 0);
                    long targetRadiusSquared = (long) targetRadius * targetRadius;
                    if (distanceSquared <= targetRadiusSquared
                            && distanceSquared < targetDistanceSquared[targetIndex]) {
                        targetDistanceSquared[targetIndex] = distanceSquared;
                        targetX[targetIndex] = blockX;
                        targetZ[targetIndex] = blockZ;
                    }
                }
            }
        }
    }

    private boolean containsAllWoodTargets() {
        for (int targetIndex : woodTargetIndexes) {
            if (!hasTargetBiome(targetIndex)) {
                return false;
            }
        }
        return true;
    }

    private boolean hasTargetBiome(int targetIndex) {
        return targetDistanceSquared[targetIndex] != Long.MAX_VALUE;
    }

    private boolean hasTargetWithinDistance(int targetIndex, int maxDistanceBlocks) {
        return targetDistanceSquared[targetIndex] != Long.MAX_VALUE
                && targetDistanceSquared[targetIndex]
                        <= (long) maxDistanceBlocks * maxDistanceBlocks;
    }

    private Map<String, Point> collectTargetBiomes() {
        Map<String, Point> found = new LinkedHashMap<>();
        for (int targetIndex = 0; targetIndex < surfaceTargets.size(); targetIndex++) {
            if (hasTargetBiome(targetIndex)) {
                found.put(surfaceTargets.get(targetIndex).name,
                        new Point(targetX[targetIndex], targetZ[targetIndex]));
            }
        }
        return found;
    }

    private BiomeRegion findNearbyBiomeRegion(
            Grid grid,
            int biomeId,
            int maxDistanceBlocks,
            int minimumSamples,
            int centerX,
            int centerZ
    ) {
        Arrays.fill(visited, (byte) 0);
        int gridSize = grid.width * grid.depth;
        long targetRadiusSquared = (long) maxDistanceBlocks * maxDistanceBlocks;
        long scanRadiusSquared = (long) SeedSearchRequirements.OCEAN_AVOIDANCE_RADIUS_BLOCKS
                * SeedSearchRequirements.OCEAN_AVOIDANCE_RADIUS_BLOCKS;

        for (int index = 0; index < gridSize; index++) {
            if (visited[index] != 0 || gridBiomeAtIndex(grid, index) != biomeId) {
                continue;
            }
            int startX = index % grid.width;
            int startZ = index / grid.width;
            int startBlockX = (grid.startScaleX + startX) * grid.scale + grid.scale / 2;
            int startBlockZ = (grid.startScaleZ + startZ) * grid.scale + grid.scale / 2;
            if (squaredDistance(startBlockX, startBlockZ, centerX, centerZ) > scanRadiusSquared) {
                visited[index] = 1;
                continue;
            }

            int head = 0;
            int tail = 0;
            queue[tail++] = index;
            visited[index] = 1;
            boolean closeEnough = false;
            Point nearestPoint = null;
            long nearestDistance = Long.MAX_VALUE;

            while (head < tail) {
                int current = queue[head++];
                int x = current % grid.width;
                int z = current / grid.width;
                int blockX = (grid.startScaleX + x) * grid.scale + grid.scale / 2;
                int blockZ = (grid.startScaleZ + z) * grid.scale + grid.scale / 2;
                long distanceSquared = squaredDistance(blockX, blockZ, centerX, centerZ);
                if (distanceSquared <= targetRadiusSquared) {
                    closeEnough = true;
                }
                if (distanceSquared <= scanRadiusSquared && distanceSquared < nearestDistance) {
                    nearestDistance = distanceSquared;
                    nearestPoint = new Point(blockX, blockZ);
                }

                tail = enqueueBiomeNeighbor(
                        grid, biomeId, current - 1, x > 0,
                        centerX, centerZ, scanRadiusSquared, tail);
                tail = enqueueBiomeNeighbor(
                        grid, biomeId, current + 1, x + 1 < grid.width,
                        centerX, centerZ, scanRadiusSquared, tail);
                tail = enqueueBiomeNeighbor(
                        grid, biomeId, current - grid.width, z > 0,
                        centerX, centerZ, scanRadiusSquared, tail);
                tail = enqueueBiomeNeighbor(
                        grid, biomeId, current + grid.width, z + 1 < grid.depth,
                        centerX, centerZ, scanRadiusSquared, tail);
            }

            if (closeEnough && tail >= minimumSamples) {
                return new BiomeRegion(nearestPoint, tail);
            }
        }
        return null;
    }

    private int enqueueBiomeNeighbor(
            Grid grid,
            int biomeId,
            int index,
            boolean inBounds,
            int centerX,
            int centerZ,
            long scanRadiusSquared,
            int tail
    ) {
        if (!inBounds) {
            return tail;
        }
        int x = index % grid.width;
        int z = index / grid.width;
        int blockX = (grid.startScaleX + x) * grid.scale + grid.scale / 2;
        int blockZ = (grid.startScaleZ + z) * grid.scale + grid.scale / 2;
        if (visited[index] == 0
                && squaredDistance(blockX, blockZ, centerX, centerZ) <= scanRadiusSquared
                && gridBiomeAtIndex(grid, index) == biomeId) {
            visited[index] = 1;
            queue[tail++] = index;
        }
        return tail;
    }

    private static int gridBiomeAtIndex(Grid grid, int index) {
        int x = index % grid.width;
        int z = index / grid.width;
        return grid.biomeAt(x, z, 0);
    }

    private boolean hasOceanBarrier(Grid grid, int centerX, int centerZ) {
        Arrays.fill(visited, (byte) 0);
        long radiusSquared = (long) SeedSearchRequirements.OCEAN_AVOIDANCE_RADIUS_BLOCKS
                * SeedSearchRequirements.OCEAN_AVOIDANCE_RADIUS_BLOCKS;

        for (int z = 0; z < grid.depth; z++) {
            int blockZ = (grid.startScaleZ + z) * grid.scale + grid.scale / 2;
            for (int x = 0; x < grid.width; x++) {
                int index = z * grid.width + x;
                if (visited[index] != 0 || !isOcean(grid.biomeAt(x, z, 0))
                        || squaredDistance(
                                (grid.startScaleX + x) * grid.scale + grid.scale / 2,
                                blockZ, centerX, centerZ) > radiusSquared) {
                    continue;
                }

                int head = 0;
                int tail = 0;
                queue[tail++] = index;
                visited[index] = 1;
                boolean touchesWest = false;
                boolean touchesEast = false;
                boolean touchesNorth = false;
                boolean touchesSouth = false;
                while (head < tail) {
                    int current = queue[head++];
                    int currentX = current % grid.width;
                    int currentZ = current / grid.width;
                    touchesWest |= currentX <= 1;
                    touchesEast |= currentX >= grid.width - 2;
                    touchesNorth |= currentZ <= 1;
                    touchesSouth |= currentZ >= grid.depth - 2;

                    tail = enqueueOceanNeighbor(grid, centerX, centerZ,
                            current - 1, currentX > 0, radiusSquared, tail);
                    tail = enqueueOceanNeighbor(grid, centerX, centerZ,
                            current + 1, currentX + 1 < grid.width, radiusSquared, tail);
                    tail = enqueueOceanNeighbor(grid, centerX, centerZ,
                            current - grid.width, currentZ > 0, radiusSquared, tail);
                    tail = enqueueOceanNeighbor(grid, centerX, centerZ,
                            current + grid.width, currentZ + 1 < grid.depth, radiusSquared, tail);
                }

                if (tail >= OCEAN_BARRIER_MIN_CELLS
                        && ((touchesWest && touchesEast) || (touchesNorth && touchesSouth))) {
                    return true;
                }
            }
        }
        return false;
    }

    private int enqueueOceanNeighbor(
            Grid grid,
            int centerX,
            int centerZ,
            int index,
            boolean inBounds,
            long radiusSquared,
            int tail
    ) {
        if (!inBounds || visited[index] != 0) {
            return tail;
        }
        int x = index % grid.width;
        int z = index / grid.width;
        int blockX = (grid.startScaleX + x) * grid.scale + grid.scale / 2;
        int blockZ = (grid.startScaleZ + z) * grid.scale + grid.scale / 2;
        if (squaredDistance(blockX, blockZ, centerX, centerZ) <= radiusSquared
                && isOcean(grid.biomeAt(x, z, 0))) {
            visited[index] = 1;
            queue[tail++] = index;
        }
        return tail;
    }

    private boolean isOcean(int biomeId) {
        return biomeId >= 0 && biomeId < oceanBiomes.length
                ? oceanBiomes[biomeId]
                : Cubiomes.isOceanic(biomeId) != 0;
    }

    private Point findAncientCity(long seed, int centerX, int centerZ) {
        int radius = SeedSearchRequirements.ANCIENT_CITY_MAX_DISTANCE_BLOCKS;
        int minRegionX = Math.floorDiv(centerX - radius, ancientCityRegionSizeBlocks) - 1;
        int maxRegionX = Math.floorDiv(centerX + radius, ancientCityRegionSizeBlocks) + 1;
        int minRegionZ = Math.floorDiv(centerZ - radius, ancientCityRegionSizeBlocks) - 1;
        int maxRegionZ = Math.floorDiv(centerZ + radius, ancientCityRegionSizeBlocks) + 1;
        long radiusSquared = (long) radius * radius;

        for (int regionZ = minRegionZ; regionZ <= maxRegionZ; regionZ++) {
            for (int regionX = minRegionX; regionX <= maxRegionX; regionX++) {
                if (Cubiomes.getStructurePos(
                        Cubiomes.Ancient_City(),
                        Cubiomes.MC_26_3(),
                        seed,
                        regionX,
                        regionZ,
                        structurePosition
                ) == 0) {
                    continue;
                }
                int blockX = Pos.x(structurePosition);
                int blockZ = Pos.z(structurePosition);
                if (squaredDistance(blockX, blockZ, centerX, centerZ) <= radiusSquared
                        && Cubiomes.isViableStructurePos(
                                Cubiomes.Ancient_City(),
                                generator,
                                blockX,
                                blockZ,
                                0
                        ) != 0) {
                    return new Point(blockX, blockZ);
                }
            }
        }
        return null;
    }

    private Point findSulfurCave(int centerX, int centerZ) {
        int radius = SeedSearchRequirements.RECENT_BIOME_PREFERRED_DISTANCE_BLOCKS;
        int startScaleX = Math.floorDiv(centerX - radius, DETAIL_SCALE);
        int startScaleZ = Math.floorDiv(centerZ - radius, DETAIL_SCALE);
        int endScaleX = Math.floorDiv(centerX + radius, DETAIL_SCALE);
        int endScaleZ = Math.floorDiv(centerZ + radius, DETAIL_SCALE);
        int width = endScaleX - startScaleX + 1;
        int depth = endScaleZ - startScaleZ + 1;
        int startY = Math.floorDiv(SeedSearchRequirements.CAVE_SCAN_MIN_Y, 4);
        int levels = caveScanLevelCount();

        setRange(caveRange, DETAIL_SCALE,
                startScaleX, startScaleZ, width, depth, startY, levels);
        generateBiomes(generator, caveCache, caveRange, width, levels, depth);

        long radiusSquared = (long) radius * radius;
        Point nearest = null;
        long nearestDistance = Long.MAX_VALUE;
        for (int y = 0; y < levels; y++) {
            for (int z = 0; z < depth; z++) {
                int blockZ = (startScaleZ + z) * DETAIL_SCALE + DETAIL_SCALE / 2;
                for (int x = 0; x < width; x++) {
                    int blockX = (startScaleX + x) * DETAIL_SCALE + DETAIL_SCALE / 2;
                    long distanceSquared = squaredDistance(blockX, blockZ, centerX, centerZ);
                    if (distanceSquared > radiusSquared
                            || gridBiome(caveCache, width, depth, x, z, y)
                            != Cubiomes.sulfur_caves()) {
                        continue;
                    }
                    if (distanceSquared < nearestDistance) {
                        nearestDistance = distanceSquared;
                        nearest = new Point(blockX, blockZ);
                    }
                }
            }
        }
        return nearest;
    }

    private boolean isSuitableSpawnBiome(int biomeId) {
        return biomeId == Cubiomes.plains()
                || biomeId == Cubiomes.forest()
                || biomeId == Cubiomes.birch_forest()
                || biomeId == Cubiomes.tall_birch_forest()
                || biomeId == Cubiomes.flower_forest()
                || biomeId == Cubiomes.dark_forest()
                || biomeId == Cubiomes.taiga()
                || biomeId == Cubiomes.snowy_taiga()
                || biomeId == Cubiomes.giant_tree_taiga()
                || biomeId == Cubiomes.giant_spruce_taiga()
                || biomeId == Cubiomes.jungle()
                || biomeId == Cubiomes.sparse_jungle()
                || biomeId == Cubiomes.bamboo_jungle()
                || biomeId == Cubiomes.cherry_grove()
                || biomeId == Cubiomes.mangrove_swamp()
                || biomeId == Cubiomes.pale_garden()
                || biomeId == Cubiomes.dappled_forest()
                || biomeId == Cubiomes.windswept_forest()
                || biomeId == Cubiomes.savanna()
                || biomeId == Cubiomes.grove();
    }

    private void indexTargetsByBiome() {
        Map<Integer, List<Integer>> indexes = new HashMap<>();
        for (int targetIndex = 0; targetIndex < surfaceTargets.size(); targetIndex++) {
            for (int biomeId : surfaceTargets.get(targetIndex).biomeIds) {
                indexes.computeIfAbsent(biomeId, ignored -> new ArrayList<>()).add(targetIndex);
            }
        }
        indexes.forEach((biomeId, targetIndexes) -> {
            if (biomeId >= 0 && biomeId < targetIndexesByBiome.length) {
                targetIndexesByBiome[biomeId] =
                        targetIndexes.stream().mapToInt(Integer::intValue).toArray();
            }
        });
    }

    private List<BiomeTarget> createWoodTargets() {
        return List.of(
                new BiomeTarget("dappled forest",
                        Set.of(Cubiomes.dappled_forest()),
                        SeedSearchRequirements.WOOD_BIOME_MAX_DISTANCE_BLOCKS),
                new BiomeTarget("spruce trees",
                        Set.of(
                                Cubiomes.taiga(),
                                Cubiomes.giant_tree_taiga(),
                                Cubiomes.giant_spruce_taiga(),
                                Cubiomes.snowy_taiga(),
                                Cubiomes.grove()
                        ),
                        SeedSearchRequirements.WOOD_BIOME_MAX_DISTANCE_BLOCKS),
                new BiomeTarget("cherry grove",
                        Set.of(Cubiomes.cherry_grove()),
                        SeedSearchRequirements.WOOD_BIOME_MAX_DISTANCE_BLOCKS),
                new BiomeTarget("mangrove swamp",
                        Set.of(Cubiomes.mangrove_swamp()),
                        SeedSearchRequirements.WOOD_BIOME_MAX_DISTANCE_BLOCKS),
                new BiomeTarget("dark oak forest",
                        Set.of(Cubiomes.dark_forest()),
                        SeedSearchRequirements.WOOD_BIOME_MAX_DISTANCE_BLOCKS),
                new BiomeTarget("savanna",
                        Set.of(Cubiomes.savanna(), Cubiomes.shattered_savanna()),
                        SeedSearchRequirements.WOOD_BIOME_MAX_DISTANCE_BLOCKS),
                new BiomeTarget("jungle",
                        Set.of(Cubiomes.jungle(), Cubiomes.sparse_jungle()),
                        SeedSearchRequirements.WOOD_BIOME_MAX_DISTANCE_BLOCKS),
                new BiomeTarget("pale oak",
                        Set.of(Cubiomes.pale_garden()),
                        SeedSearchRequirements.WOOD_BIOME_MAX_DISTANCE_BLOCKS),
                new BiomeTarget("bamboo",
                        Set.of(Cubiomes.bamboo_jungle(), Cubiomes.bamboo_jungle_hills()),
                        SeedSearchRequirements.WOOD_BIOME_MAX_DISTANCE_BLOCKS)
        );
    }

    private List<BiomeTarget> createRecentSurfaceTargets() {
        return List.of(
                new BiomeTarget("dappled forest",
                        Set.of(Cubiomes.dappled_forest()),
                        SeedSearchRequirements.RECENT_BIOME_PREFERRED_DISTANCE_BLOCKS),
                new BiomeTarget("cherry grove",
                        Set.of(Cubiomes.cherry_grove()),
                        SeedSearchRequirements.RECENT_BIOME_PREFERRED_DISTANCE_BLOCKS),
                new BiomeTarget("mangrove swamp",
                        Set.of(Cubiomes.mangrove_swamp()),
                        SeedSearchRequirements.RECENT_BIOME_PREFERRED_DISTANCE_BLOCKS),
                new BiomeTarget("pale garden",
                        Set.of(Cubiomes.pale_garden()),
                        SeedSearchRequirements.RECENT_BIOME_PREFERRED_DISTANCE_BLOCKS)
        );
    }

    private List<BiomeTarget> createSurfaceTargets() {
        List<BiomeTarget> targets = new ArrayList<>(woodTargets);
        targets.add(new BiomeTarget("desert",
                Set.of(Cubiomes.desert()),
                SeedSearchRequirements.DESERT_MAX_DISTANCE_BLOCKS));
        targets.add(new BiomeTarget("mushroom fields",
                Set.of(Cubiomes.mushroom_fields()),
                SeedSearchRequirements.MUSHROOM_ISLAND_MAX_DISTANCE_BLOCKS
                        + COARSE_PREFILTER_SAFETY_MARGIN_BLOCKS));
        return List.copyOf(targets);
    }

    private MemorySegment allocateBiomeCache(int width, int levels, int depth, int scale) {
        long elementCount = Cubiomes.getMinCacheSize(generator, scale, width, levels, depth);
        if (elementCount <= 0 || elementCount > Integer.MAX_VALUE / Integer.BYTES) {
            throw new IllegalStateException("Cubiomes returned an invalid biome cache size.");
        }
        return arena.allocate(
                elementCount * Integer.BYTES,
                Cubiomes.C_INT.byteAlignment());
    }

    private void setRange(
            MemorySegment range,
            int scale,
            int startScaleX,
            int startScaleZ,
            int width,
            int depth,
            int y,
            int levels
    ) {
        Range.scale(range, scale);
        Range.x(range, startScaleX);
        Range.z(range, startScaleZ);
        Range.sx(range, width);
        Range.sz(range, depth);
        Range.y(range, y);
        Range.sy(range, levels);
    }

    private static void generateBiomes(
            MemorySegment generator,
            MemorySegment cache,
            MemorySegment range,
            int width,
            int levels,
            int depth
    ) {
        int result = Cubiomes.genBiomes(generator, cache, range);
        if (result != 0) {
            throw new IllegalStateException(
                    "Cubiomes failed to generate biomes for range "
                            + width + "x" + levels + "x" + depth + ".");
        }
    }

    private static int gridBiome(
            MemorySegment cache,
            int width,
            int depth,
            int x,
            int z,
            int y
    ) {
        long index = ((long) y * depth + z) * width + x;
        return cache.getAtIndex(Cubiomes.C_INT, index);
    }

    private static int maximumGridSide(int blockRadius, int scale) {
        return Math.floorDiv(blockRadius * 2, scale) + 3;
    }

    private static int caveScanLevelCount() {
        return (SeedSearchRequirements.CAVE_SCAN_MAX_Y
                - SeedSearchRequirements.CAVE_SCAN_MIN_Y)
                / SeedSearchRequirements.CAVE_SCAN_STEP + 1;
    }

    private static long squaredDistance(int x, int z, int centerX, int centerZ) {
        long dx = (long) x - centerX;
        long dz = (long) z - centerZ;
        return dx * dx + dz * dz;
    }

    private int score(SearchResult result) {
        int recentBiomeCount = recentSurfaceBiomeCount(result);
        int preferenceScore = recentBiomeCount
                + (result.sulfurCave == null ? 0 : 3)
                + (result.ancientCity == null ? 0 : 2)
                + (result.spawnBiome == Cubiomes.plains() ? 1 : 0);
        return preferenceScore;
    }

    private void printResult(long seed, SearchResult result, int preferenceScore) {
        int recentBiomeCount = recentSurfaceBiomeCount(result);
        System.out.printf("%nMATCH seed=%d score=%d/10%n", seed, preferenceScore);
        System.out.printf("  Spawn: %s (%s)%n", result.spawn, biomeName(result.spawnBiome));
        System.out.printf("  Mushroom island: %s (%d connected samples)%n",
                result.mushroomIsland.nearestPoint, result.mushroomIsland.sampleCount);
        System.out.printf("  Dappled forest: %s (%d connected samples)%n",
                result.dappledForest.nearestPoint, result.dappledForest.sampleCount);
        System.out.printf("  Desert: %s (%d connected samples)%n",
                result.desert.nearestPoint, result.desert.sampleCount);
        for (BiomeTarget target : woodTargets) {
            System.out.printf("  %-24s %s%n", target.name + ":", result.surfaceBiomes.get(target.name));
        }
        System.out.println("  ancient city: " + optionalPoint(result.ancientCity));
        System.out.println("  sulfur caves: " + optionalPoint(result.sulfurCave));
        System.out.println("  recent surface biomes within "
                + SeedSearchRequirements.RECENT_BIOME_PREFERRED_DISTANCE_BLOCKS + " blocks: "
                + recentBiomeCount + "/" + recentSurfaceTargets.size());
        System.out.printf("  Teleport: /tp %d ~ %d%n", result.spawn.x, result.spawn.z);
    }

    private int recentSurfaceBiomeCount(SearchResult result) {
        long preferredRadiusSquared = (long)
                SeedSearchRequirements.RECENT_BIOME_PREFERRED_DISTANCE_BLOCKS
                * SeedSearchRequirements.RECENT_BIOME_PREFERRED_DISTANCE_BLOCKS;
        int count = 0;
        for (BiomeTarget target : recentSurfaceTargets) {
            String locationName = target.name.equals("pale garden") ? "pale oak" : target.name;
            Point point = result.surfaceBiomes.get(locationName);
            if (point != null
                    && squaredDistance(point.x, point.z, result.spawn.x, result.spawn.z)
                    <= preferredRadiusSquared) {
                count++;
            }
        }
        return count;
    }

    private String biomeName(int biomeId) {
        if (biomeId == Cubiomes.plains()) return "plains";
        for (BiomeTarget target : woodTargets) {
            if (target.biomeIds.contains(biomeId)) return target.name;
        }
        return "biome id " + biomeId;
    }

    private static String optionalPoint(Point point) {
        return point == null ? "not found within range" : point.toString();
    }

    @Override
    public void close() {
        arena.close();
    }

    private record Grid(
            MemorySegment cache,
            int startScaleX,
            int startScaleZ,
            int width,
            int depth,
            int scale
    ) {
        private int biomeAt(int x, int z, int y) {
            return gridBiome(cache, width, depth, x, z, y);
        }
    }

    private record Point(int x, int z) {
        @Override
        public String toString() {
            return "(" + x + ", " + z + ")";
        }
    }

    private record BiomeRegion(Point nearestPoint, int sampleCount) {
    }

    private record SearchResult(
            Point spawn,
            int spawnBiome,
            Map<String, Point> surfaceBiomes,
            BiomeRegion mushroomIsland,
            BiomeRegion dappledForest,
            BiomeRegion desert,
            Point ancientCity,
            Point sulfurCave
    ) {
        private SearchResult {
            surfaceBiomes = Map.copyOf(surfaceBiomes);
        }
    }

    private record Match(long seed, SearchResult result, int score) {
    }

    private record SearchBatch(List<Match> matches) {
    }

    private static final class SearchProgress {
        private final long startTime = System.nanoTime();
        private final AtomicLong tested = new AtomicLong();
        private final AtomicLong matches = new AtomicLong();
        private final AtomicLong nextProgress = new AtomicLong(DEFAULT_PROGRESS_INTERVAL);

        private void record(boolean matched) {
            long completed = tested.incrementAndGet();
            if (matched) {
                matches.incrementAndGet();
            }
            long threshold = nextProgress.get();
            if (completed >= threshold
                    && nextProgress.compareAndSet(threshold, threshold + DEFAULT_PROGRESS_INTERVAL)) {
                double seconds = (System.nanoTime() - startTime) / 1_000_000_000.0;
                synchronized (System.out) {
                    System.out.printf("Progress: %,d seeds tested (%.1f seeds/s), %,d matches%n",
                            completed, completed / seconds, matches.get());
                }
            }
        }
    }

    private record BiomeTarget(String name, Set<Integer> biomeIds, int maxDistanceBlocks) {
    }
}
