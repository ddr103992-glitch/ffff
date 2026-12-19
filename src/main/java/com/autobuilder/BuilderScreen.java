package com.autobuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/** The builder menu (opens with B): pick a schematic, choose where to build, press Start. */
public class BuilderScreen extends Screen {
	private static final int PAGE_SIZE = 6;

	// remembered between openings
	private static String selected;
	private static int page;
	private static boolean atCrosshair;

	private List<Path> files = new ArrayList<>();
	private List<Schematic.Entry> loaded;
	private final List<String> info = new ArrayList<>();
	private boolean autoLoaded;

	public BuilderScreen() {
		super(Component.literal("Auto Builder"));
	}

	@Override
	protected void init() {
		this.files = this.listFiles();
		int pages = Math.max(1, (this.files.size() + PAGE_SIZE - 1) / PAGE_SIZE);
		page = Math.min(page, pages - 1);

		int cx = this.width / 2;
		int top = 40;

		for (int i = 0; i < PAGE_SIZE; i++) {
			int idx = page * PAGE_SIZE + i;
			if (idx >= this.files.size()) {
				break;
			}
			String name = this.files.get(idx).getFileName().toString();
			boolean isSel = name.equals(selected);
			this.addRenderableWidget(Button.builder(Component.literal((isSel ? "> " : "") + name), b -> this.select(name))
					.bounds(cx - 110, top + i * 22, 220, 20).build());
		}

		int navY = top + PAGE_SIZE * 22 + 2;
		this.addRenderableWidget(Button.builder(Component.literal("<"), b -> {
			page = Math.max(0, page - 1);
			this.rebuildWidgets();
		}).bounds(cx - 110, navY, 40, 20).build());
		this.addRenderableWidget(Button.builder(Component.literal("Обновить список"), b -> this.rebuildWidgets())
				.bounds(cx - 66, navY, 132, 20).build());
		this.addRenderableWidget(Button.builder(Component.literal(">"), b -> {
			page = Math.min(pages - 1, page + 1);
			this.rebuildWidgets();
		}).bounds(cx + 70, navY, 40, 20).build());

		this.addRenderableWidget(Button.builder(
				Component.literal("Место: " + (atCrosshair ? "блок, на который смотрю" : "3 блока перед собой")), b -> {
					atCrosshair = !atCrosshair;
					this.rebuildWidgets();
				}).bounds(cx - 110, navY + 26, 220, 20).build());

		int bottom = this.height - 28;
		boolean running = AutoBuilder.BOT.isRunning();
		this.addRenderableWidget(Button.builder(Component.literal("Начать стройку"), b -> this.start())
				.bounds(cx - 110, bottom, 106, 20).build()).active = !running && this.loaded != null;
		this.addRenderableWidget(Button.builder(Component.literal("Остановить"), b -> {
			AutoBuilder.BOT.stop("Остановлено.");
			this.rebuildWidgets();
		}).bounds(cx + 4, bottom, 106, 20).build()).active = running;

		if (selected != null && this.loaded == null && !this.autoLoaded) {
			this.autoLoaded = true;
			this.select(selected);
		}
	}

	private List<Path> listFiles() {
		Path dir = AutoBuilder.schematicsDir();
		try {
			Files.createDirectories(dir);
			try (Stream<Path> s = Files.list(dir)) {
				return s.filter(p -> {
					String n = p.getFileName().toString().toLowerCase();
					return n.endsWith(".nbt") || n.endsWith(".litematic");
				}).sorted().toList();
			}
		} catch (IOException e) {
			return new ArrayList<>();
		}
	}

	private void select(String name) {
		selected = name;
		this.info.clear();
		this.loaded = null;
		try {
			List<Schematic.Entry> entries = Schematic.load(AutoBuilder.schematicsDir().resolve(name));
			if (entries.isEmpty()) {
				this.info.add("В схеме нет блоков.");
			} else {
				this.loaded = entries;
				this.info.add("Блоков: " + entries.size() + ". Материалы (нужно / есть у вас):");
				Map<Block, Integer> counts = new HashMap<>();
				for (Schematic.Entry e : entries) {
					counts.merge(e.block(), 1, Integer::sum);
				}
				counts.entrySet().stream()
						.sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
						.limit(5)
						.forEach(e -> this.info.add("  " + e.getKey().getName().getString() + ": " + e.getValue()
								+ " / " + this.have(e.getKey())));
				if (counts.size() > 5) {
					this.info.add("  ...и ещё " + (counts.size() - 5) + " видов блоков");
				}
				this.info.add("Чего не хватит, персонаж добудет сам.");
			}
		} catch (Exception ex) {
			this.info.add("Не удалось прочитать схему: " + ex.getMessage());
		}
		this.rebuildWidgets();
	}

	private int have(Block block) {
		int n = 0;
		var player = Minecraft.getInstance().player;
		if (player == null) {
			return 0;
		}
		for (int i = 0; i < 36; i++) {
			ItemStack s = player.getInventory().getItem(i);
			if (s.is(block.asItem())) {
				n += s.getCount();
			}
		}
		return n;
	}

	private void start() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null || this.loaded == null || selected == null) {
			return;
		}
		BlockPos origin = mc.player.blockPosition().relative(mc.player.getDirection(), 3);
		if (atCrosshair) {
			HitResult hit = mc.hitResult;
			if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK) {
				origin = bhr.getBlockPos().above();
			} else {
				mc.player.sendSystemMessage(Component.literal("[AutoBuilder] Вы не смотрите на блок, строю перед собой."));
			}
		}
		AutoBuilder.BOT.start(selected, this.loaded, origin);
		this.onClose();
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
		super.extractRenderState(graphics, mouseX, mouseY, delta);
		int cx = this.width / 2;
		graphics.text(this.font, "Auto Builder", cx - this.font.width("Auto Builder") / 2, 12, 0xFFFFFFFF, true);

		if (this.files.isEmpty()) {
			String t1 = "Папка со схемами пуста. Положите файлы .nbt или .litematic сюда:";
			String t2 = AutoBuilder.schematicsDir().toString();
			graphics.text(this.font, t1, cx - this.font.width(t1) / 2, 60, 0xFFFFAA00, true);
			graphics.text(this.font, t2, cx - this.font.width(t2) / 2, 74, 0xFFAAAAAA, true);
		}

		int y = 40 + PAGE_SIZE * 22 + 56;
		for (String line : this.info) {
			graphics.text(this.font, line, cx - 110, y, 0xFFE0E0E0, true);
			y += 11;
		}

		if (AutoBuilder.BOT.isRunning()) {
			String st = AutoBuilder.BOT.status();
			graphics.text(this.font, st, cx - this.font.width(st) / 2, this.height - 42, 0xFF55FF55, true);
		}
	}
}
