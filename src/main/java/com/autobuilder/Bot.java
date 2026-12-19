package com.autobuilder;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** The builder: decides what to do each tick (place, mine, pick up, walk). Runs on the client thread. */
public final class Bot {
	private enum State { IDLE, DECIDE, GOTO_PLACE, PLACING, MINE_SELECT, GOTO_MINE, MINING, PICKUP }

	private enum Nav { ARRIVED, MOVING, FAILED }

	private record Job(BlockPos pos, Block block) { }

	private static final double REACH = 4.0;
	private static final int PLACE_DELAY_TICKS = 4;
	private static final int MIN_HEALTH = 8;

	private final Minecraft mc = Minecraft.getInstance();

	private State state = State.IDLE;
	private String name = "";
	private List<Job> jobs = new ArrayList<>();
	private int totalJobs;

	private final Map<Long, Integer> placeFails = new HashMap<>();
	private final Map<Block, Integer> gatherFails = new HashMap<>();
	private final Set<Block> unobtainable = new HashSet<>();
	private final Set<Long> badMine = new HashSet<>();

	private Job placeTarget;
	private int placeCooldown;

	private Block gatherBlock;
	private int gatherUntil;
	private int countBefore;
	private BlockPos mineTarget;
	private BlockPos minedAt;
	private int stateTicks;

	// navigation
	private List<BlockPos> path;
	private int pathIdx;
	private int repathTimer;
	private int stuckTicks;
	private Vec3 lastPos = Vec3.ZERO;
	private int stuckCount;

	public boolean isRunning() {
		return this.state != State.IDLE;
	}

	// ------------------------------------------------------------------ control

	public void start(String name, List<Schematic.Entry> entries, BlockPos origin) {
		this.name = name;
		this.jobs = new ArrayList<>(entries.size());
		for (Schematic.Entry e : entries) {
			this.jobs.add(new Job(origin.offset(e.rel()), e.block()));
		}
		this.totalJobs = this.jobs.size();
		this.placeFails.clear();
		this.gatherFails.clear();
		this.unobtainable.clear();
		this.badMine.clear();
		this.resetNav();
		this.state = State.DECIDE;
		this.say("Строю «" + name + "»: " + this.totalJobs + " блоков. Остановить: /build stop");
	}

	public void stop(String why) {
		if (this.state != State.IDLE) {
			this.say(why);
		}
		this.state = State.IDLE;
		this.releaseKeys();
		this.resetNav();
	}

	public String status() {
		if (this.state == State.IDLE) {
			return "Не строю.";
		}
		return "«" + this.name + "»: осталось " + this.todo().size() + " из " + this.totalJobs + ", состояние: " + this.state;
	}

	// ------------------------------------------------------------------ tick

	public void tick() {
		if (this.state == State.IDLE) {
			return;
		}
		LocalPlayer player = this.mc.player;
		ClientLevel level = this.mc.level;
		if (player == null || level == null) {
			this.state = State.IDLE;
			return;
		}
		if (player.isDeadOrDying()) {
			this.stop("Персонаж погиб, стройка остановлена.");
			return;
		}
		if (player.getHealth() < MIN_HEALTH) {
			this.stop("Мало здоровья, стройка остановлена.");
			return;
		}
		if (this.mc.gui.screen() != null) {
			this.releaseKeys();
			return;
		}

		this.stateTicks++;
		if (this.placeCooldown > 0) {
			this.placeCooldown--;
		}

		if (this.stateTicks % 40 == 0) {
			player.displayClientMessage(Component.literal("Стройка: осталось " + this.todo().size() + "/" + this.totalJobs), true);
		}

		switch (this.state) {
			case DECIDE -> this.decide(player, level);
			case GOTO_PLACE -> this.tickGotoPlace(player, level);
			case PLACING -> this.tickPlacing(player, level);
			case MINE_SELECT -> this.tickMineSelect(player, level);
			case GOTO_MINE -> this.tickGotoMine(player, level);
			case MINING -> this.tickMining(player, level);
			case PICKUP -> this.tickPickup(player, level);
			default -> { }
		}
	}

	private void enter(State s) {
		this.state = s;
		this.stateTicks = 0;
		this.resetNav();
	}

	// ------------------------------------------------------------------ planning

	private List<Job> todo() {
		ClientLevel level = this.mc.level;
		List<Job> list = new ArrayList<>();
		if (level == null) {
			return list;
		}
		for (Job j : this.jobs) {
			if (!level.hasChunkAt(j.pos())) {
				continue;
			}
			BlockState cur = level.getBlockState(j.pos());
			if (cur.is(j.block())) {
				continue;
			}
			if (!cur.isAir() && !cur.canBeReplaced()) {
				continue; // something else is already there, leave it
			}
			if (this.placeFails.getOrDefault(j.pos().asLong(), 0) >= 3) {
				continue;
			}
			list.add(j);
		}
		return list;
	}

	private void decide(LocalPlayer player, ClientLevel level) {
		List<Job> todo = this.todo();
		if (todo.isEmpty()) {
			this.stop("Готово! Постройка «" + this.name + "» закончена.");
			return;
		}

		Job best = null;
		boolean bestInReach = false;
		for (Job j : todo) {
			if (this.count(j.block().asItem()) == 0 || !this.hasSupport(level, j.pos())) {
				continue;
			}
			boolean inReach = this.canPlaceFrom(player, j.pos());
			if (best == null || this.better(player, j, inReach, best, bestInReach)) {
				best = j;
				bestInReach = inReach;
			}
		}

		if (best != null) {
			this.placeTarget = best;
			this.enter(bestInReach ? State.PLACING : State.GOTO_PLACE);
			return;
		}

		// Nothing can be placed with what we carry: find what is missing and go mine it.
		Map<Block, Integer> need = new HashMap<>();
		Block first = null;
		List<Job> byHeight = new ArrayList<>(todo);
		byHeight.sort(Comparator.comparingInt(j -> j.pos().getY()));
		for (Job j : byHeight) {
			need.merge(j.block(), 1, Integer::sum);
		}
		int missingAmount = 0;
		for (Job j : byHeight) {
			Block b = j.block();
			int missing = need.get(b) - this.count(b.asItem());
			if (missing > 0 && !this.unobtainable.contains(b)) {
				first = b;
				missingAmount = missing;
				break;
			}
		}

		if (first == null) {
			this.stop(this.describeStuck(todo, need));
			return;
		}
		if (player.getInventory().getFreeSlot() == -1) {
			this.stop("Инвентарь полон, освободите место и запустите снова.");
			return;
		}

		this.gatherBlock = first;
		this.gatherUntil = this.count(first.asItem()) + Math.min(missingAmount, 64);
		this.say("Добываю: " + first.getName().getString() + " (нужно ещё " + missingAmount + ")");
		this.enter(State.MINE_SELECT);
	}

	private String describeStuck(List<Job> todo, Map<Block, Integer> need) {
		StringBuilder sb = new StringBuilder("Не могу продолжить. ");
		List<String> lines = new ArrayList<>();
		for (Map.Entry<Block, Integer> e : need.entrySet()) {
			int have = this.count(e.getKey().asItem());
			if (have < e.getValue()) {
				lines.add(e.getKey().getName().getString() + ": не хватает " + (e.getValue() - have)
						+ (this.unobtainable.contains(e.getKey()) ? " (не удаётся добыть, положите в инвентарь)" : ""));
			}
		}
		if (lines.isEmpty()) {
			sb.append("Оставшиеся блоки некуда ставить (нет опоры рядом).");
		} else {
			sb.append(String.join("; ", lines)).append(". Положите блоки и запустите /build start снова.");
		}
		return sb.toString();
	}

	private boolean better(LocalPlayer p, Job a, boolean aIn, Job b, boolean bIn) {
		if (aIn != bIn) {
			return aIn;
		}
		if (a.pos().getY() != b.pos().getY()) {
			return a.pos().getY() < b.pos().getY();
		}
		return a.pos().distSqr(p.blockPosition()) < b.pos().distSqr(p.blockPosition());
	}

	private boolean hasSupport(ClientLevel level, BlockPos pos) {
		for (Direction d : Direction.values()) {
			BlockPos n = pos.relative(d);
			if (!level.hasChunkAt(n)) {
				continue;
			}
			BlockState s = level.getBlockState(n);
			if (!s.isAir() && !s.canBeReplaced() && s.getFluidState().isEmpty()) {
				return true;
			}
		}
		return false;
	}

	private boolean canPlaceFrom(LocalPlayer p, BlockPos target) {
		BlockPos feet = p.blockPosition();
		if (feet.equals(target) || feet.above().equals(target)) {
			return false;
		}
		return p.getEyePosition().distanceToSqr(Vec3.atCenterOf(target)) <= REACH * REACH;
	}

	// ------------------------------------------------------------------ placing

	private void tickGotoPlace(LocalPlayer player, ClientLevel level) {
		Job t = this.placeTarget;
		if (t == null || level.getBlockState(t.pos()).is(t.block())) {
			this.enter(State.DECIDE);
			return;
		}
		Nav r = this.navigate(player, level, cell -> this.cellCanPlace(cell, t.pos()), t.pos(), REACH - 0.3);
		if (r == Nav.ARRIVED) {
			this.enter(State.PLACING);
		} else if (r == Nav.FAILED || this.stateTicks > 1500) {
			this.failPlace(t);
			this.enter(State.DECIDE);
		}
	}

	private boolean cellCanPlace(BlockPos cell, BlockPos target) {
		if (cell.equals(target) || cell.above().equals(target)) {
			return false;
		}
		Vec3 eye = new Vec3(cell.getX() + 0.5, cell.getY() + 1.62, cell.getZ() + 0.5);
		return eye.distanceToSqr(Vec3.atCenterOf(target)) <= (REACH - 0.3) * (REACH - 0.3);
	}

	private void tickPlacing(LocalPlayer player, ClientLevel level) {
		this.releaseKeys();
		Job t = this.placeTarget;
		if (t == null) {
			this.enter(State.DECIDE);
			return;
		}
		if (level.getBlockState(t.pos()).is(t.block())) {
			this.enter(State.DECIDE);
			return;
		}
		if (this.placeCooldown > 0) {
			return;
		}
		if (!this.canPlaceFrom(player, t.pos())) {
			this.enter(State.GOTO_PLACE);
			return;
		}

		Item item = t.block().asItem();
		if (!this.selectItem(player, item)) {
			return; // swapping into the hotbar, try again next tick
		}

		BlockHitResult hit = this.findPlaceFace(player, level, t.pos());
		if (hit == null) {
			this.failPlace(t);
			this.enter(State.DECIDE);
			return;
		}

		this.lookAt(player, hit.getLocation());
		InteractionResult result = this.mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
		if (result.consumesAction()) {
			player.swing(InteractionHand.MAIN_HAND);
		}
		this.placeCooldown = PLACE_DELAY_TICKS;

		if (!level.getBlockState(t.pos()).is(t.block())) {
			// The client usually updates instantly; if not, count a failure and move on.
			this.failPlace(t);
		}
		this.enter(State.DECIDE);
	}

	private void failPlace(Job t) {
		this.placeFails.merge(t.pos().asLong(), 1, Integer::sum);
	}

	private BlockHitResult findPlaceFace(LocalPlayer player, ClientLevel level, BlockPos target) {
		Vec3 eye = player.getEyePosition();
		for (Direction d : Direction.values()) {
			BlockPos n = target.relative(d);
			BlockState s = level.getBlockState(n);
			if (s.isAir() || s.canBeReplaced() || !s.getFluidState().isEmpty()) {
				continue;
			}
			Direction face = d.getOpposite();
			Vec3 loc = Vec3.atCenterOf(n).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
			if (eye.distanceToSqr(loc) > (REACH + 0.4) * (REACH + 0.4)) {
				continue;
			}
			BlockHitResult clip = level.clip(new ClipContext(eye, loc, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
			if (clip.getType() == HitResult.Type.MISS || clip.getBlockPos().equals(n)) {
				return new BlockHitResult(loc, face, n, false);
			}
		}
		return null;
	}

	// ------------------------------------------------------------------ mining

	private Set<Block> sourcesFor(Block need) {
		Set<Block> s = new HashSet<>();
		s.add(need);
		if (need == Blocks.COBBLESTONE) {
			s.add(Blocks.STONE);
		} else if (need == Blocks.COBBLED_DEEPSLATE) {
			s.add(Blocks.DEEPSLATE);
		} else if (need == Blocks.DIRT) {
			s.add(Blocks.GRASS_BLOCK);
			s.add(Blocks.PODZOL);
			s.add(Blocks.MYCELIUM);
		}
		return s;
	}

	private void tickMineSelect(LocalPlayer player, ClientLevel level) {
		Set<Block> sources = this.sourcesFor(this.gatherBlock);
		BlockPos found = null;
		for (int radius : new int[] {16, 32, 48}) {
			found = this.scan(player, level, sources, radius);
			if (found != null) {
				break;
			}
		}
		if (found == null) {
			this.say("Не нашёл поблизости: " + this.gatherBlock.getName().getString());
			this.unobtainable.add(this.gatherBlock);
			this.enter(State.DECIDE);
			return;
		}
		this.mineTarget = found;
		this.countBefore = this.count(this.gatherBlock.asItem());
		this.enter(State.GOTO_MINE);
	}

	private BlockPos scan(LocalPlayer player, ClientLevel level, Set<Block> sources, int radius) {
		BlockPos c = player.blockPosition();
		BlockPos bestExposed = null;
		BlockPos bestAny = null;
		double dExposed = Double.MAX_VALUE;
		double dAny = Double.MAX_VALUE;
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
		for (int dx = -radius; dx <= radius; dx++) {
			for (int dz = -radius; dz <= radius; dz++) {
				for (int dy = -Math.min(radius, 24); dy <= Math.min(radius, 24); dy++) {
					m.set(c.getX() + dx, c.getY() + dy, c.getZ() + dz);
					if (!level.hasChunkAt(m)) {
						continue;
					}
					BlockState s = level.getBlockState(m);
					if (!sources.contains(s.getBlock())) {
						continue;
					}
					long key = m.asLong();
					if (this.badMine.contains(key) || this.nearLava(level, m)) {
						continue;
					}
					double d = m.distSqr(c);
					if (d < dAny) {
						dAny = d;
						bestAny = m.immutable();
					}
					if (d < dExposed && this.exposed(level, m)) {
						dExposed = d;
						bestExposed = m.immutable();
					}
				}
			}
		}
		return bestExposed != null ? bestExposed : bestAny;
	}

	private boolean exposed(ClientLevel level, BlockPos p) {
		for (Direction d : Direction.values()) {
			if (Pathfinder.passable(level, p.relative(d))) {
				return true;
			}
		}
		return false;
	}

	private boolean nearLava(ClientLevel level, BlockPos p) {
		for (Direction d : Direction.values()) {
			BlockPos n = p.relative(d);
			if (level.hasChunkAt(n) && level.getBlockState(n).getFluidState().is(FluidTags.LAVA)) {
				return true;
			}
		}
		return false;
	}

	private void tickGotoMine(LocalPlayer player, ClientLevel level) {
		BlockPos t = this.mineTarget;
		if (t == null || level.getBlockState(t).isAir()) {
			this.enter(State.MINE_SELECT);
			return;
		}
		if (this.inMineReach(player, t)) {
			this.releaseKeys();
			this.enter(State.MINING);
			return;
		}
		Nav r = this.navigate(player, level, cell -> this.cellCanMine(cell, t), t, REACH - 0.4);
		if (r == Nav.ARRIVED) {
			this.enter(State.MINING);
		} else if (r == Nav.FAILED || this.stateTicks > 1500) {
			this.badMine.add(t.asLong());
			this.enter(State.MINE_SELECT);
		}
	}

	private boolean cellCanMine(BlockPos cell, BlockPos target) {
		if (cell.equals(target) || cell.above().equals(target)) {
			return false;
		}
		Vec3 eye = new Vec3(cell.getX() + 0.5, cell.getY() + 1.62, cell.getZ() + 0.5);
		return eye.distanceToSqr(Vec3.atCenterOf(target)) <= (REACH - 0.4) * (REACH - 0.4);
	}

	private boolean inMineReach(LocalPlayer player, BlockPos t) {
		return player.getEyePosition().distanceToSqr(Vec3.atCenterOf(t)) <= REACH * REACH
				&& !player.blockPosition().equals(t) && !player.blockPosition().above().equals(t);
	}

	private void tickMining(LocalPlayer player, ClientLevel level) {
		this.releaseKeys();
		BlockPos t = this.mineTarget;
		if (t == null) {
			this.enter(State.MINE_SELECT);
			return;
		}
		if (level.getBlockState(t).isAir() || !this.sourcesFor(this.gatherBlock).contains(level.getBlockState(t).getBlock())) {
			this.minedAt = t;
			this.mc.gameMode.stopDestroyBlock();
			this.enter(State.PICKUP);
			return;
		}
		if (!this.inMineReach(player, t)) {
			this.enter(State.GOTO_MINE);
			return;
		}
		if (this.stateTicks > 400) {
			this.badMine.add(t.asLong());
			this.mc.gameMode.stopDestroyBlock();
			this.enter(State.MINE_SELECT);
			return;
		}

		// If something blocks the line of sight, dig that block first.
		BlockPos digging = t;
		Vec3 eye = player.getEyePosition();
		BlockHitResult clip = level.clip(new ClipContext(eye, Vec3.atCenterOf(t), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
		if (clip.getType() == HitResult.Type.BLOCK && !clip.getBlockPos().equals(t)) {
			digging = clip.getBlockPos();
		}
		BlockState ds = level.getBlockState(digging);
		if (ds.getDestroySpeed(level, digging) < 0 || this.nearLava(level, digging)) {
			this.badMine.add(t.asLong());
			this.enter(State.MINE_SELECT);
			return;
		}

		this.selectBestTool(player, ds);
		Direction face = clip.getType() == HitResult.Type.BLOCK && clip.getBlockPos().equals(digging)
				? clip.getDirection() : Direction.UP;
		this.lookAt(player, Vec3.atCenterOf(digging));
		this.mc.gameMode.continueDestroyBlock(digging, face);
		player.swing(InteractionHand.MAIN_HAND);
	}

	private void tickPickup(LocalPlayer player, ClientLevel level) {
		BlockPos m = this.minedAt;
		ItemEntity nearest = null;
		if (m != null) {
			double bd = Double.MAX_VALUE;
			for (ItemEntity e : level.getEntitiesOfClass(ItemEntity.class, new AABB(m).inflate(8))) {
				double d = e.distanceToSqr(player);
				if (d < bd && d < 12 * 12) {
					bd = d;
					nearest = e;
				}
			}
		}

		boolean timeUp = this.stateTicks > 160;
		if (nearest == null || timeUp) {
			this.finishMined();
			return;
		}

		BlockPos ip = nearest.blockPosition();
		Nav r = this.navigate(player, level, cell -> cell.distSqr(ip) <= 2, ip, 1.0);
		if (r == Nav.FAILED) {
			this.finishMined();
		}
	}

	private void finishMined() {
		this.releaseKeys();
		int now = this.count(this.gatherBlock.asItem());
		if (now <= this.countBefore) {
			int f = this.gatherFails.merge(this.gatherBlock, 1, Integer::sum);
			if (f >= 3) {
				this.unobtainable.add(this.gatherBlock);
				this.say("Не получается добыть " + this.gatherBlock.getName().getString()
						+ " (нужен другой инструмент или другой способ получения).");
			}
		} else {
			this.gatherFails.put(this.gatherBlock, 0);
		}

		boolean full = this.mc.player.getInventory().getFreeSlot() == -1;
		if (now >= this.gatherUntil || full || this.unobtainable.contains(this.gatherBlock)) {
			this.enter(State.DECIDE);
		} else {
			this.enter(State.MINE_SELECT);
		}
	}

	// ------------------------------------------------------------------ inventory helpers

	private int count(Item item) {
		LocalPlayer p = this.mc.player;
		int n = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack s = p.getInventory().getItem(i);
			if (s.is(item)) {
				n += s.getCount();
			}
		}
		return n;
	}

	/** Puts the item into the selected hotbar slot. Returns true when it is ready to use this tick. */
	private boolean selectItem(LocalPlayer p, Item item) {
		for (int i = 0; i < 9; i++) {
			if (p.getInventory().getItem(i).is(item)) {
				p.getInventory().setSelectedSlot(i);
				return true;
			}
		}
		for (int i = 9; i < 36; i++) {
			if (p.getInventory().getItem(i).is(item)) {
				int hotbar = this.freeOrAnyHotbarSlot(p);
				p.getInventory().setSelectedSlot(hotbar);
				this.mc.gameMode.handleInventoryMouseClick(p.inventoryMenu.containerId, i, hotbar, ClickType.SWAP, p);
				return false;
			}
		}
		return false;
	}

	private int freeOrAnyHotbarSlot(LocalPlayer p) {
		for (int i = 0; i < 9; i++) {
			if (p.getInventory().getItem(i).isEmpty()) {
				return i;
			}
		}
		return p.getInventory().getSelectedSlot();
	}

	private void selectBestTool(LocalPlayer p, BlockState state) {
		float best = 1.0f;
		int slot = -1;
		for (int i = 0; i < 9; i++) {
			float s = p.getInventory().getItem(i).getDestroySpeed(state);
			if (s > best) {
				best = s;
				slot = i;
			}
		}
		if (slot >= 0) {
			p.getInventory().setSelectedSlot(slot);
		}
	}

	// ------------------------------------------------------------------ navigation

	private void resetNav() {
		this.path = null;
		this.pathIdx = 0;
		this.repathTimer = 0;
		this.stuckTicks = 0;
		this.stuckCount = 0;
	}

	private Nav navigate(LocalPlayer player, ClientLevel level, Predicate<BlockPos> goal, BlockPos hint, double reach) {
		BlockPos feet = player.blockPosition();
		if (goal.test(feet) && player.onGround()) {
			this.releaseKeys();
			return Nav.ARRIVED;
		}

		if (this.path == null || this.pathIdx >= this.path.size() || --this.repathTimer <= 0) {
			Pathfinder.Result r = Pathfinder.find(level, feet, goal, hint, reach);
			if (r == null) {
				this.releaseKeys();
				return Nav.FAILED;
			}
			this.path = r.path();
			this.pathIdx = Math.min(1, this.path.size());
			this.repathTimer = 60;
		}

		// skip ahead if we are already standing on a later node
		for (int i = Math.min(this.path.size() - 1, this.pathIdx + 3); i >= this.pathIdx; i--) {
			if (this.path.get(i).equals(feet)) {
				this.pathIdx = i + 1;
				break;
			}
		}
		if (this.pathIdx >= this.path.size()) {
			this.releaseKeys();
			this.repathTimer = 0;
			return Nav.MOVING;
		}

		// stuck detection
		Vec3 pos = player.position();
		if (pos.distanceToSqr(this.lastPos) < 0.0025) {
			this.stuckTicks++;
		} else {
			this.stuckTicks = 0;
		}
		this.lastPos = pos;
		if (this.stuckTicks > 30) {
			this.stuckTicks = 0;
			this.repathTimer = 0;
			if (++this.stuckCount > 4) {
				this.releaseKeys();
				return Nav.FAILED;
			}
		}

		BlockPos next = this.path.get(this.pathIdx);
		Vec3 target = Vec3.atBottomCenterOf(next);
		this.lookYaw(player, target);
		this.mc.options.keyUp.setDown(true);
		this.mc.options.keyJump.setDown(next.getY() > feet.getY() && player.onGround());
		return Nav.MOVING;
	}

	private void releaseKeys() {
		if (this.mc.options != null) {
			this.mc.options.keyUp.setDown(false);
			this.mc.options.keyJump.setDown(false);
		}
	}

	private void lookYaw(LocalPlayer p, Vec3 target) {
		double dx = target.x - p.getX();
		double dz = target.z - p.getZ();
		p.setYRot((float) (Mth.atan2(dz, dx) * 180.0 / Math.PI) - 90.0f);
		p.setXRot(0);
	}

	private void lookAt(LocalPlayer p, Vec3 target) {
		Vec3 eye = p.getEyePosition();
		double dx = target.x - eye.x;
		double dy = target.y - eye.y;
		double dz = target.z - eye.z;
		double horiz = Math.sqrt(dx * dx + dz * dz);
		p.setYRot((float) (Mth.atan2(dz, dx) * 180.0 / Math.PI) - 90.0f);
		p.setXRot((float) -(Mth.atan2(dy, horiz) * 180.0 / Math.PI));
	}

	private void say(String msg) {
		if (this.mc.player != null) {
			this.mc.player.sendSystemMessage(Component.literal("[AutoBuilder] " + msg));
		}
	}
}
