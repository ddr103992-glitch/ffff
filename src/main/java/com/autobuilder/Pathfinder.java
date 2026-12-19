package com.autobuilder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.Predicate;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Simple A* on block cells: walk, step up 1, drop up to 3. Avoids water, lava, fire, cobwebs. */
public final class Pathfinder {
	private static final int MAX_NODES = 5000;
	private static final Direction[] HORIZONTAL = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};

	public record Result(List<BlockPos> path, boolean complete) { }

	private static final class Node {
		final BlockPos pos;
		Node parent;
		double g;
		double f;
		double h;

		Node(BlockPos pos) {
			this.pos = pos;
		}
	}

	private Pathfinder() { }

	public static boolean passable(ClientLevel level, BlockPos p) {
		if (!level.hasChunkAt(p)) {
			return false;
		}
		BlockState s = level.getBlockState(p);
		if (!s.getCollisionShape(level, p).isEmpty() || !s.getFluidState().isEmpty()) {
			return false;
		}
		return !(s.is(Blocks.FIRE) || s.is(Blocks.SOUL_FIRE) || s.is(Blocks.COBWEB)
				|| s.is(Blocks.SWEET_BERRY_BUSH) || s.is(Blocks.POWDER_SNOW) || s.is(Blocks.NETHER_PORTAL));
	}

	private static boolean solidFloor(ClientLevel level, BlockPos p) {
		if (!level.hasChunkAt(p)) {
			return false;
		}
		BlockState s = level.getBlockState(p);
		return s.isFaceSturdy(level, p, Direction.UP) && !s.is(Blocks.MAGMA_BLOCK) && !s.is(Blocks.CACTUS);
	}

	public static boolean canStand(ClientLevel level, BlockPos feet) {
		return passable(level, feet) && passable(level, feet.above()) && solidFloor(level, feet.below());
	}

	public static Result find(ClientLevel level, BlockPos start, Predicate<BlockPos> goal, BlockPos hint, double reach) {
		Map<BlockPos, Node> nodes = new HashMap<>();
		PriorityQueue<Node> open = new PriorityQueue<>((a, b) -> Double.compare(a.f, b.f));
		Map<BlockPos, Boolean> closed = new HashMap<>();

		Node s = new Node(start);
		s.h = heuristic(start, hint, reach);
		s.f = s.h;
		nodes.put(start, s);
		open.add(s);
		Node best = s;
		int expanded = 0;

		while (!open.isEmpty() && expanded < MAX_NODES) {
			Node cur = open.poll();
			if (closed.put(cur.pos, Boolean.TRUE) != null) {
				continue;
			}
			expanded++;

			if (goal.test(cur.pos)) {
				return new Result(build(cur), true);
			}
			if (cur.h < best.h) {
				best = cur;
			}

			for (Neighbor n : neighbors(level, cur.pos)) {
				if (closed.containsKey(n.pos)) {
					continue;
				}
				double g = cur.g + n.cost;
				Node ex = nodes.get(n.pos);
				if (ex == null) {
					ex = new Node(n.pos);
					ex.h = heuristic(n.pos, hint, reach);
					nodes.put(n.pos, ex);
				} else if (g >= ex.g) {
					continue;
				}
				ex.g = g;
				ex.parent = cur;
				ex.f = g + ex.h;
				open.add(ex);
			}
		}

		if (best != s && best.h < s.h - 1.0) {
			return new Result(build(best), false);
		}
		return null;
	}

	private static double heuristic(BlockPos p, BlockPos hint, double reach) {
		double dx = p.getX() - hint.getX();
		double dy = p.getY() - hint.getY();
		double dz = p.getZ() - hint.getZ();
		return Math.max(0, Math.sqrt(dx * dx + dy * dy + dz * dz) - reach);
	}

	private static List<BlockPos> build(Node end) {
		List<BlockPos> path = new ArrayList<>();
		for (Node n = end; n != null; n = n.parent) {
			path.add(n.pos);
		}
		Collections.reverse(path);
		return path;
	}

	private record Neighbor(BlockPos pos, double cost) { }

	private static List<Neighbor> neighbors(ClientLevel level, BlockPos p) {
		List<Neighbor> out = new ArrayList<>(8);
		for (Direction d : HORIZONTAL) {
			BlockPos base = p.relative(d);

			if (canStand(level, base)) {
				out.add(new Neighbor(base, 1.0));
			}

			// step up one block
			BlockPos up = base.above();
			if (passable(level, p.above(2)) && canStand(level, up)) {
				out.add(new Neighbor(up, 1.8));
			}

			// walk off an edge and drop up to 3 blocks
			if (passable(level, base) && passable(level, base.above())) {
				for (int drop = 1; drop <= 3; drop++) {
					BlockPos c = base.below(drop);
					if (canStand(level, c)) {
						out.add(new Neighbor(c, 1.0 + 0.4 * drop));
						break;
					}
					if (!passable(level, c)) {
						break;
					}
				}
			}
		}
		return out;
	}
}
