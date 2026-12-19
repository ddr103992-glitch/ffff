package com.autobuilder;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;

/** Loads .nbt (structure block) and .litematic files. Only block types are used, not block state properties. */
public final class Schematic {
	public record Entry(BlockPos rel, Block block) { }

	private Schematic() { }

	public static List<Entry> load(Path file) throws IOException {
		CompoundTag root = NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
		List<Entry> raw = file.getFileName().toString().toLowerCase().endsWith(".litematic")
				? readLitematic(root) : readStructure(root);

		// normalize so the minimum corner is (0,0,0)
		int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
		for (Entry e : raw) {
			minX = Math.min(minX, e.rel().getX());
			minY = Math.min(minY, e.rel().getY());
			minZ = Math.min(minZ, e.rel().getZ());
		}
		List<Entry> out = new ArrayList<>(raw.size());
		for (Entry e : raw) {
			out.add(new Entry(e.rel().offset(-minX, -minY, -minZ), e.block()));
		}
		return out;
	}

	private static Block blockByName(String name) {
		return BuiltInRegistries.BLOCK.getValue(Identifier.parse(name));
	}

	private static boolean skip(Block b) {
		String n = BuiltInRegistries.BLOCK.getKey(b).getPath();
		return n.equals("air") || n.equals("cave_air") || n.equals("void_air") || n.equals("structure_void")
				|| n.equals("jigsaw") || n.equals("structure_block") || n.equals("barrier");
	}

	private static List<Entry> readStructure(CompoundTag root) {
		ListTag paletteTag = root.getListOrEmpty("palette");
		Block[] palette = new Block[paletteTag.size()];
		for (int i = 0; i < palette.length; i++) {
			palette[i] = blockByName(paletteTag.getCompoundOrEmpty(i).getStringOr("Name", "minecraft:air"));
		}
		List<Entry> list = new ArrayList<>();
		ListTag blocks = root.getListOrEmpty("blocks");
		for (int i = 0; i < blocks.size(); i++) {
			CompoundTag b = blocks.getCompoundOrEmpty(i);
			int state = b.getIntOr("state", 0);
			if (state < 0 || state >= palette.length || skip(palette[state])) {
				continue;
			}
			ListTag pos = b.getListOrEmpty("pos");
			list.add(new Entry(new BlockPos(pos.getIntOr(0, 0), pos.getIntOr(1, 0), pos.getIntOr(2, 0)), palette[state]));
		}
		return list;
	}

	private static List<Entry> readLitematic(CompoundTag root) {
		List<Entry> list = new ArrayList<>();
		CompoundTag regions = root.getCompoundOrEmpty("Regions");
		for (String name : regions.keySet()) {
			CompoundTag region = regions.getCompoundOrEmpty(name);
			CompoundTag p = region.getCompoundOrEmpty("Position");
			CompoundTag s = region.getCompoundOrEmpty("Size");
			int px = p.getIntOr("x", 0), py = p.getIntOr("y", 0), pz = p.getIntOr("z", 0);
			int sx = s.getIntOr("x", 0), sy = s.getIntOr("y", 0), sz = s.getIntOr("z", 0);
			int ax = Math.abs(sx), ay = Math.abs(sy), az = Math.abs(sz);
			int ox = px + Math.min(0, sx + 1), oy = py + Math.min(0, sy + 1), oz = pz + Math.min(0, sz + 1);

			ListTag paletteTag = region.getListOrEmpty("BlockStatePalette");
			Block[] palette = new Block[paletteTag.size()];
			for (int i = 0; i < palette.length; i++) {
				palette[i] = blockByName(paletteTag.getCompoundOrEmpty(i).getStringOr("Name", "minecraft:air"));
			}
			long[] data = region.getLongArray("BlockStates").orElse(new long[0]);
			int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(Math.max(1, palette.length - 1)));
			long mask = (1L << bits) - 1;

			for (int y = 0; y < ay; y++) {
				for (int z = 0; z < az; z++) {
					for (int x = 0; x < ax; x++) {
						long index = ((long) y * az + z) * ax + x;
						long start = index * bits;
						int word = (int) (start >>> 6);
						int off = (int) (start & 63);
						if (word >= data.length) {
							continue;
						}
						long v = data[word] >>> off;
						if (off + bits > 64 && word + 1 < data.length) {
							v |= data[word + 1] << (64 - off);
						}
						int id = (int) (v & mask);
						if (id < palette.length && !skip(palette[id])) {
							list.add(new Entry(new BlockPos(ox + x, oy + y, oz + z), palette[id]));
						}
					}
				}
			}
		}
		return list;
	}
}
