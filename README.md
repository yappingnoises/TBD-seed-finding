
# Minecraft 26.3 Seed Finder

Run a bounded seed search:

```shell
./gradlew run --args="--start=-99999999999 --end=99999999999 --limit=10 --output=seeds.txt"

```
Just stop the search whenever you feel like it. If you want to use more threads, add `--threads=number`. Current speed is ~250 seeds/second. 

To get the seed map, just run this command below

```
./gradlew run --args="--render-seeds=seeds.txt --map-output=seed-maps --map-radius=4096 --map-scale=16"

```

If you do not get any matches, try and tweak with the parameters in `SeedSearchRequirements.java`.

