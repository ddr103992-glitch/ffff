# Auto Builder (Fabric, Minecraft 26.3, client-only)

Put the jar and Fabric API into mods/. Put schematics (.nbt or .litematic) into <game folder>/schematics/.

Press U (rebindable in Controls) to open the menu: pick a schematic, choose where to build, press "Start".
Press U again while building to see progress or press "Stop".

The bot places blocks from your inventory; when it runs out it mines the missing block type itself
(cobblestone from stone, dirt from grass, logs, sand, etc. - blocks that drop themselves), picks up the drops and continues.
Keep a pickaxe/axe/shovel in the hotbar. Block orientation (stairs, slabs, logs) is NOT preserved: only block types.

Build: Java 25, Gradle 9.6.0, Loom 1.17. `gradle wrapper --gradle-version 9.6.0` then `./gradlew build`.
