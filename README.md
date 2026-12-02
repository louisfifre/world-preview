# world-preview

<img src="docs/media/board-hero.png" alt="World preview. See the world a seed and its terrain settings give, before anyone plays in it." width="100%">

world-preview shows what a Minecraft world will look like before anyone plays in it. You give it a seed and your mods. It asks the game's own world generator where the land, the seas and the biomes are, and writes the answer as map files. No world is created, so a map takes seconds where the game would take many minutes.

It draws nothing itself. [Outpost Tools](https://github.com/louisfifre/outpost-tools) is the window that runs it and shows the maps. You can also run it alone and read its files.

## What the maps show

<img src="docs/media/board-views.png" alt="The same area in four views: biomes, flat land, relief, temperature." width="100%">
<img src="docs/media/board-biomes.png" alt="Three biomes shown alone on the map, beside the list of biomes with their width and their share." width="100%">
<img src="docs/media/board-relief.png" alt="The biome map draped over the real heights, seen from low above the sea." width="100%">

- **The ground and the biomes**, on a square around the centre of the world.
- **Sketches first.** A rough map comes within seconds, then finer ones.
- **What lies around it**: cuts through the ground, the ores, and where each structure would start.

Trees and caves are not on the map: it tells how big and how high the land is, not how it feels to walk in.

## Try it

You need Windows 10 or 11, [Rust](https://rustup.rs), Java 25 with its JDK, and a folder of mods for Fabric that holds [Tectonic](https://modrinth.com/mod/tectonic).

```powershell
cargo build --release --manifest-path driver/Cargo.toml
driver/target/release/world-preview.exe --pack C:\Code\my-pack --dir C:\Code\preview-work --seed cap-1
```

The engine runs a Minecraft server, so the first run stops and asks you to accept Minecraft's EULA yourself.

[docs/reference.md](docs/reference.md) holds every option, the format of each file, the timings and the limits. [docs/setup.md](docs/setup.md) tells how a run works.

## Licence

The code and the scripts of this repository are under the [GNU General Public License v3.0](LICENSE). The mods you run it with are not part of it: each keeps its own licence. Minecraft is a trademark of Mojang; this project is not affiliated with Mojang or Microsoft.

The former page is set in [IBM Plex Mono](https://github.com/IBM/plex), by IBM under the [SIL Open Font License 1.1](https://github.com/IBM/plex/blob/master/LICENSE.txt), embedded in the page (release `@ibm/plex-mono@2.5.0`).
