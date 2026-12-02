# Minecraft 26.3 Seed Finder

Run a bounded seed search with:

```shell
./gradlew run --args="--start=-99999999999 --end=0 --limit=10 --output=seeds.txt" &&
./gradlew run --args="--render-seeds=updated-seeds.txt --map-output=seed-maps --map-radius=4096 --map-scale=16"
```

Renders the seeds along with that  

By default this writes one spawn-centered PNG per seed under `seed-maps/`, at
16 blocks per pixel and a 4,096-block radius. Use  to change the output
directory, radius, or resolution. Supported map scales are 16 and 64 blocks
per pixel. The spawn is marked at the center; the image shows surface biomes
using Cubiomes' palette, not structures or underground features.

The hard filters are a plains or tree-bearing spawn, a connected dappled-forest
region of at least 64 sampled cells with some of it within 500 blocks, every
listed wood biome within 3,000 blocks (one of taiga, mega taiga, snowy taiga,
or grove satisfies the spruce-tree requirement), a connected desert region of
at least 1,000 sampled cells within 4,000 blocks, a
connected mushroom-fields area of at least 1,024 sampled cells with some of it
within 1,500 blocks, no frozen or deep-frozen ocean within 2,000 blocks, and no
connected ocean biome crossing the 4,000-block search area. There are no
badlands requirements.

Biomes are sampled on a 64-block grid for an early prefilter and confirmed on a
16-block horizontal grid. The prefilter rejects seeds without the required
wood and desert biomes, nearby dappled forest, or a nearby mushroom-fields
candidate; it uses a 256-block distance margin for the latter two to avoid
rejecting candidates due to coarse sampling. Exact distance and connected-area
requirements are confirmed on the fine grid. At that resolution, 64 connected
samples represent about 16,384 square blocks (roughly a 128-by-128-block square
if compact); 1,000 desert samples represent about 256,000 square blocks, and
1,024 samples represent about 262,144 square blocks. These thresholds
measure connected sampled area, not a particular shape or exact dimensions.
The ocean-barrier filter rejects an ocean-biome component that crosses between
opposite edges of that sampled area.

Ancient City, cherry grove, mangrove swamp, pale garden, and sulfur caves are
preferences rather than rejection conditions. Matches are scored for these
features, with extra weight for sulfur caves, an Ancient City, and a plains
spawn. Sulfur caves are sampled every four vertical blocks from Y=-64 to Y=-8
and every 16 horizontal blocks within 2,000 blocks.
