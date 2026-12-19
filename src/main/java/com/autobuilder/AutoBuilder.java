package com.autobuilder;

import com.mojang.blaze3d.platform.InputConstants;

import net.minecraft.client.KeyMapping;
import net.minecraft.resources.Identifier;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Path;

public class AutoBuilder implements ClientModInitializer {
	public static final String MOD_ID = "autobuilder";
	public static final Bot BOT = new Bot();

	private KeyMapping menuKey;

	public static Path schematicsDir() {
		return FabricLoader.getInstance().getGameDir().resolve("schematics");
	}

	@Override
	public void onInitializeClient() {
		KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "main"));
		this.menuKey = KeyMappingHelper.registerKeyMapping(
				new KeyMapping("key.autobuilder.menu", InputConstants.Type.KEYBOARD, InputConstants.KEY_U, category));

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			while (this.menuKey.consumeClick()) {
				if (client.player != null && client.gui.screen() == null) {
					client.gui.setScreen(new BuilderScreen());
				}
			}
			BOT.tick();
		});
	}
}
