package com.clo;

import dev.xpple.cubiomes.Cubiomes;
import dev.xpple.cubiomes.CubiomesInit;
import dev.xpple.cubiomes.Generator;
import dev.xpple.cubiomes.Pos;
import dev.xpple.cubiomes.Range;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;

public final class SeedMapExporter {
    private static final int SURFACE_Y = 64;
    private static final long MAX_IMAGE_PIXELS = 25_000_000;

    private SeedMapExporter() {
    }

    public static void export(Path seedFile, Path outputDirectory, int radiusBlocks, int scale)
            throws IOException {
        if (radiusBlocks < 1) {
            throw new IllegalArgumentException("Map radius must be positive.");
        }
        if (scale != 16 && scale != 64) {
            throw new IllegalArgumentException("Map scale must be 16 or 64 blocks per pixel.");
        }

        List<String> lines = Files.readAllLines(seedFile, StandardCharsets.UTF_8);
        Files.createDirectories(outputDirectory);
        CubiomesInit.load();

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment generator = Generator.allocate(arena);
            MemorySegment colors = arena.allocate(256L * 3, Cubiomes.C_CHAR.byteAlignment());
            Cubiomes.setupGenerator(generator, Cubiomes.MC_26_3(), 0);
            Cubiomes.initBiomeColors(colors);

            int exported = 0;
            for (int lineNumber = 1; lineNumber <= lines.size(); lineNumber++) {
                String line = lines.get(lineNumber - 1).trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }

                long seed;
                try {
                    seed = Long.parseLong(line);
                } catch (NumberFormatException exception) {
                    throw new IOException("Invalid seed on line " + lineNumber + ": " + line,
                            exception);
                }
                Path outputFile = outputDirectory.resolve(seed + ".png");
                renderSeed(seed, outputFile, radiusBlocks, scale, generator, colors);
                exported++;
                System.out.printf("Rendered seed %d: %s%n", seed, outputFile.toAbsolutePath());
            }
            System.out.printf("Exported %d seed map(s) to %s%n",
                    exported, outputDirectory.toAbsolutePath());
        }
    }

    private static void renderSeed(
            long seed,
            Path outputFile,
            int radiusBlocks,
            int scale,
            MemorySegment generator,
            MemorySegment colors
    ) throws IOException {
        Cubiomes.applySeed(generator, Cubiomes.DIM_OVERWORLD(), seed);
        try (Arena mapArena = Arena.ofConfined()) {
            MemorySegment spawn = Cubiomes.getSpawn(mapArena, generator);
            int spawnX = Pos.x(spawn);
            int spawnZ = Pos.z(spawn);

            int startX = Math.floorDiv(spawnX - radiusBlocks, scale);
            int startZ = Math.floorDiv(spawnZ - radiusBlocks, scale);
            int endX = Math.floorDiv(spawnX + radiusBlocks, scale);
            int endZ = Math.floorDiv(spawnZ + radiusBlocks, scale);
            int width = endX - startX + 1;
            int height = endZ - startZ + 1;
            long pixelCount = (long) width * height;
            if (pixelCount > MAX_IMAGE_PIXELS) {
                throw new IllegalArgumentException("Requested map is too large: "
                        + width + "x" + height + " pixels.");
            }

            MemorySegment range = Range.allocate(mapArena);
            setRange(range, scale, startX, startZ, width, height);
            long cacheElements = Cubiomes.getMinCacheSize(generator, scale, width, 1, height);
            if (cacheElements <= 0 || cacheElements > Long.MAX_VALUE / Integer.BYTES) {
                throw new IllegalStateException("Cubiomes returned an invalid biome map cache size.");
            }
            MemorySegment biomeCache = mapArena.allocate(
                    cacheElements * Integer.BYTES,
                    Cubiomes.C_INT.byteAlignment());
            int result = Cubiomes.genBiomes(generator, biomeCache, range);
            if (result != 0) {
                throw new IllegalStateException(
                        "Cubiomes failed to generate a biome map for seed " + seed + ".");
            }

            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            for (int z = 0; z < height; z++) {
                for (int x = 0; x < width; x++) {
                    int biomeId = biomeCache.getAtIndex(Cubiomes.C_INT, (long) z * width + x);
                    image.setRGB(x, z, biomeColor(colors, biomeId));
                }
            }
            drawSpawnMarker(image, Math.floorDiv(spawnX, scale) - startX,
                    Math.floorDiv(spawnZ, scale) - startZ);
            if (!ImageIO.write(image, "png", outputFile.toFile())) {
                throw new IOException("No PNG writer is available for " + outputFile);
            }
        }
    }

    private static void setRange(
            MemorySegment range,
            int scale,
            int startX,
            int startZ,
            int width,
            int height
    ) {
        Range.scale(range, scale);
        Range.x(range, startX);
        Range.z(range, startZ);
        Range.sx(range, width);
        Range.sz(range, height);
        Range.y(range, SURFACE_Y / 4);
        Range.sy(range, 1);
    }

    private static int biomeColor(MemorySegment colors, int biomeId) {
        if (biomeId < 0 || biomeId >= 256) {
            return Color.MAGENTA.getRGB();
        }
        long colorOffset = (long) biomeId * 3;
        int red = Byte.toUnsignedInt(colors.getAtIndex(Cubiomes.C_CHAR, colorOffset));
        int green = Byte.toUnsignedInt(colors.getAtIndex(Cubiomes.C_CHAR, colorOffset + 1));
        int blue = Byte.toUnsignedInt(colors.getAtIndex(Cubiomes.C_CHAR, colorOffset + 2));
        return (red << 16) | (green << 8) | blue;
    }

    private static void drawSpawnMarker(BufferedImage image, int centerX, int centerZ) {
        for (int offset = -6; offset <= 6; offset++) {
            setPixelIfInside(image, centerX + offset, centerZ, Color.WHITE.getRGB());
            setPixelIfInside(image, centerX, centerZ + offset, Color.WHITE.getRGB());
        }
        for (int offset = -4; offset <= 4; offset++) {
            setPixelIfInside(image, centerX + offset, centerZ, Color.RED.getRGB());
            setPixelIfInside(image, centerX, centerZ + offset, Color.RED.getRGB());
        }
        setPixelIfInside(image, centerX, centerZ, Color.BLACK.getRGB());
    }

    private static void setPixelIfInside(BufferedImage image, int x, int z, int color) {
        if (x >= 0 && x < image.getWidth() && z >= 0 && z < image.getHeight()) {
            image.setRGB(x, z, color);
        }
    }
}
