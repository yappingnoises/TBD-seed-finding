package com.clo;

import java.io.IOException;
import java.nio.file.Path;

public class Main {
    private static final long DEFAULT_SEED_START = 0;
    private static final long DEFAULT_SEED_END = 1_000_000_000L;
    private static final int DEFAULT_RESULT_LIMIT = 1;
    private static final int DEFAULT_MAP_RADIUS_BLOCKS = 4_096;
    private static final int DEFAULT_MAP_SCALE = 16;

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--help")) {
            printUsage();
            return;
        }

        long seedStart = DEFAULT_SEED_START;
        long seedEnd = DEFAULT_SEED_END;
        int resultLimit = DEFAULT_RESULT_LIMIT;
        int threadCount = Math.max(1, Runtime.getRuntime().availableProcessors());
        Path outputFile = Path.of("seeds.txt");
        Path renderSeedFile = null;
        Long analyzeSeed = null;
        Path mapOutputDirectory = Path.of("seed-maps");
        int mapRadiusBlocks = DEFAULT_MAP_RADIUS_BLOCKS;
        int mapScale = DEFAULT_MAP_SCALE;
        boolean fineScan = false;
        for (String arg : args) {
            if (arg.startsWith("--start=")) {
                seedStart = Long.parseLong(arg.substring("--start=".length()));
            } else if (arg.startsWith("--end=")) {
                seedEnd = Long.parseLong(arg.substring("--end=".length()));
            } else if (arg.startsWith("--limit=")) {
                resultLimit = Integer.parseInt(arg.substring("--limit=".length()));
            } else if (arg.startsWith("--threads=")) {
                threadCount = Integer.parseInt(arg.substring("--threads=".length()));
            } else if (arg.startsWith("--output=")) {
                outputFile = Path.of(arg.substring("--output=".length()));
            } else if (arg.startsWith("--render-seeds=")) {
                renderSeedFile = Path.of(arg.substring("--render-seeds=".length()));
            } else if (arg.startsWith("--analyze-seed=")) {
                analyzeSeed = Long.parseLong(arg.substring("--analyze-seed=".length()));
            } else if (arg.startsWith("--map-output=")) {
                mapOutputDirectory = Path.of(arg.substring("--map-output=".length()));
            } else if (arg.startsWith("--map-radius=")) {
                mapRadiusBlocks = Integer.parseInt(arg.substring("--map-radius=".length()));
            } else if (arg.startsWith("--map-scale=")) {
                mapScale = Integer.parseInt(arg.substring("--map-scale=".length()));
            } else if (arg.equals("--fine")) {
                fineScan = true;
            } else {
                throw new IllegalArgumentException("Unknown argument: " + arg + System.lineSeparator()
                        + "Run with --help to see usage.");
            }
        }

        if (renderSeedFile != null) {
            if (analyzeSeed != null) {
                throw new IllegalArgumentException(
                        "--render-seeds and --analyze-seed cannot be used together.");
            }
            SeedMapExporter.export(renderSeedFile, mapOutputDirectory, mapRadiusBlocks, mapScale);
            return;
        }

        try (MinecraftSeedFinder finder = new MinecraftSeedFinder(fineScan)) {
            if (analyzeSeed != null) {
                finder.analyzeSeed(analyzeSeed);
            } else {
                finder.search(seedStart, seedEnd, resultLimit, threadCount, outputFile);
            }
        }
    }

    private static void printUsage() {
        System.out.println("Usage: SpiderVillage [--start=<seed>] [--end=<exclusive-seed>]"
                + " [--limit=<matches>] [--threads=<count>] [--output=<file>] [--fine]");
        System.out.println("       SpiderVillage --render-seeds=<file> [--map-output=<directory>]"
                + " [--map-radius=<blocks>] [--map-scale=16|64]");
        System.out.println("       SpiderVillage --analyze-seed=<seed>");
        System.out.println("Searches Minecraft " + SeedSearchRequirements.TARGET_MINECRAFT_VERSION
                + " Java seeds. Defaults: --start=" + DEFAULT_SEED_START
                + " --end=" + DEFAULT_SEED_END
                + " --limit=" + DEFAULT_RESULT_LIMIT
                + " --threads=" + Math.max(1, Runtime.getRuntime().availableProcessors())
                + " --output=seeds.txt. All matches are saved; --limit controls console details. "
                + "--fine disables the coarse 64-block prefilter.");
        System.out.println("Map export reads one seed per line and writes one PNG per seed, centered on "
                + "world spawn. Defaults: --map-output=seed-maps --map-radius="
                + DEFAULT_MAP_RADIUS_BLOCKS + " --map-scale=" + DEFAULT_MAP_SCALE
                + " (blocks per pixel).");
        System.out.println("Seed analysis reports the nearest and largest connected desert, badlands, "
                + "and mushroom-fields regions within the search radius.");
        System.out.println(SeedSearchRequirements.describe());
    }
}
