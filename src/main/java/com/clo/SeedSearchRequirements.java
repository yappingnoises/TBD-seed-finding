package com.clo;

import java.util.List;

public final class SeedSearchRequirements {
    public static final String TARGET_MINECRAFT_VERSION = "26.3";
    public static final int MUSHROOM_ISLAND_MIN_SAMPLES = 512;
    public static final int CAVE_SCAN_MIN_Y = -64;
    public static final int CAVE_SCAN_MAX_Y = -8;
    public static final int CAVE_SCAN_STEP = 4;

    public static final int MUSHROOM_ISLAND_MAX_DISTANCE_BLOCKS = 1_500;
    public static final int DAPPLED_FOREST_MIN_CHUNKS = 256;
    public static final int DAPPLED_FOREST_MAX_DISTANCE_BLOCKS = 500;
    public static final int WOOD_BIOME_MAX_DISTANCE_BLOCKS = 3_000;
    public static final int DESERT_MIN_SAMPLES = 1_000;
    public static final int RECENT_BIOME_PREFERRED_DISTANCE_BLOCKS = 2_000;
    public static final int ANCIENT_CITY_MAX_DISTANCE_BLOCKS = 3_000;
    public static final int DESERT_MAX_DISTANCE_BLOCKS = 4_000;
    public static final int FROZEN_OCEAN_AVOIDANCE_RADIUS_BLOCKS = 2_000;
    public static final int OCEAN_AVOIDANCE_RADIUS_BLOCKS = 3_000;

    public static final List<String> REQUIRED_WOOD_BIOMES = List.of(
            "dappled forest",
            "spruce trees (taiga, mega taiga, or snowy taiga/grove)",
            "cherry grove",
            "mangrove swamp",
            "dark oak forest",
            "savanna",
            "jungle",
            "pale oak",
            "bamboo"
    );

    public static final List<String> RECENT_BIOMES = List.of(
            "dappled forest",
            "cherry grove",
            "mangrove swamp",
            "pale garden",
            "sulfur caves"
    );

    private SeedSearchRequirements() {
    }

    public static String describe() {
        return "Target Minecraft " + TARGET_MINECRAFT_VERSION
                + ", mushroom island minimum samples: " + MUSHROOM_ISLAND_MIN_SAMPLES
                + ", cave scan min y: " + CAVE_SCAN_MIN_Y
                + ", cave scan max y: " + CAVE_SCAN_MAX_Y
                + ", cave scan step: " + CAVE_SCAN_STEP
                + ", mushroom island max distance blocks: " + MUSHROOM_ISLAND_MAX_DISTANCE_BLOCKS
                + ", dappled forest min chunks: " + DAPPLED_FOREST_MIN_CHUNKS
                + ", dappled forest max distance blocks: " + DAPPLED_FOREST_MAX_DISTANCE_BLOCKS
                + ", wood biome max distance blocks: " + WOOD_BIOME_MAX_DISTANCE_BLOCKS
                + ", desert minimum connected samples: " + DESERT_MIN_SAMPLES
                + ", recent biome preferred distance blocks: " + RECENT_BIOME_PREFERRED_DISTANCE_BLOCKS
                + ", ancient city max distance blocks: " + ANCIENT_CITY_MAX_DISTANCE_BLOCKS
                + ", desert max distance blocks: " + DESERT_MAX_DISTANCE_BLOCKS
                + ", frozen ocean avoidance radius blocks: "
                + FROZEN_OCEAN_AVOIDANCE_RADIUS_BLOCKS
                + ", ocean avoidance radius blocks: " + OCEAN_AVOIDANCE_RADIUS_BLOCKS;
    }
}
