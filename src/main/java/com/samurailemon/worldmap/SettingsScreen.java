package com.samurailemon.worldmap;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

import java.util.function.Consumer;

/**
 * The mod's settings, on the game's blank GUI panel ({@link BlankPanel}) with its own buttons: one
 * row per setting, each a button that flips it, with a tooltip saying what it does. Changes apply
 * and save at once. Drawn over the map (dimmed), and returns to it.
 */
final class SettingsScreen extends Screen {
	private static final int PANEL_WIDTH = 240, MARGIN = 10, INNER = PANEL_WIDTH - 2 * MARGIN;
	private static final int TITLE_ROW = 10, FIRST_ROW = 26, ROW = 24;

	@Nullable private final Screen parent;
	private int panelX, panelY, panelHeight;
	private int rows;

	SettingsScreen(@Nullable Screen parent) {
		super(Component.translatable("cartographers_atlas.settings.title"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		Settings settings = Settings.INSTANCE;
		rows = 0;
		panelHeight = FIRST_ROW + 7 * ROW + 6 + 20 + MARGIN;
		panelX = (width - PANEL_WIDTH) / 2;
		panelY = (height - panelHeight) / 2;

		addRenderableWidget(CycleButton.<Settings.CompassMode>builder(mode -> Component.translatable(
						"cartographers_atlas.settings.compass." + mode.name().toLowerCase(java.util.Locale.ROOT)))
				.withValues(Settings.CompassMode.values())
				.withInitialValue(settings.compassMode)
				.withTooltip(mode -> Tooltip.create(Component.translatable("cartographers_atlas.settings.compass.tooltip")))
				.create(panelX + MARGIN, rowY(), INNER, 20, Component.translatable("cartographers_atlas.settings.compass"), (button, mode) -> {
					settings.compassMode = mode;
					settings.save();
				}));
		rows++;
		addRenderableWidget(CycleButton.<Settings.WaypointDisplay>builder(where -> Component.translatable(
						"cartographers_atlas.settings.waypointDisplay." + where.name().toLowerCase(java.util.Locale.ROOT)))
				.withValues(Settings.WaypointDisplay.values())
				.withInitialValue(settings.waypointDisplay)
				.withTooltip(where -> Tooltip.create(Component.translatable("cartographers_atlas.settings.waypointDisplay.tooltip")))
				.create(panelX + MARGIN, rowY(), INNER, 20, Component.translatable("cartographers_atlas.settings.waypointDisplay"), (button, where) -> {
					settings.waypointDisplay = where;
					settings.save();
				}));
		rows++;
		toggle("deathWaypoints", settings.deathWaypoints, on -> settings.deathWaypoints = on);
		// Auto or Off rather than On or Off: on, it still only switches when underground.
		addRenderableWidget(CycleButton.<Boolean>builder(on -> on ? Component.translatable("cartographers_atlas.settings.caveMode.auto") : CommonComponents.OPTION_OFF)
				.withValues(true, false)
				.withInitialValue(settings.caveMode)
				.withTooltip(on -> Tooltip.create(Component.translatable("cartographers_atlas.settings.caveMode.tooltip")))
				.create(panelX + MARGIN, rowY(), INNER, 20, Component.translatable("cartographers_atlas.settings.caveMode"), (button, on) -> {
					settings.caveMode = on;
					settings.save();
				}));
		rows++;
		toggle("blockInfo", settings.blockInfo, on -> settings.blockInfo = on);
		toggle("paths", settings.paths, on -> settings.paths = on);
		addRenderableWidget(CycleButton.<Settings.MapStyle>builder(style -> Component.translatable(
						"cartographers_atlas.settings.mapStyle." + style.name().toLowerCase(java.util.Locale.ROOT)))
				.withValues(Settings.MapStyle.values())
				.withInitialValue(settings.mapStyle)
				.withTooltip(style -> Tooltip.create(Component.translatable("cartographers_atlas.settings.mapStyle.tooltip")))
				.create(panelX + MARGIN, rowY(), INNER, 20, Component.translatable("cartographers_atlas.settings.mapStyle"), (button, style) -> {
					settings.mapStyle = style;
					settings.save();
					MapCache.INSTANCE.clear(); // drawn again, in the new style
				}));
		rows++;

		addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> onClose())
				.bounds(panelX + MARGIN, panelY + panelHeight - MARGIN - 20, INNER, 20).build());
	}

	/** An On/Off button for one setting, labeled and explained by its translation keys. */
	private void toggle(String key, boolean value, Consumer<Boolean> set) {
		addRenderableWidget(CycleButton.onOffBuilder(value)
				.withTooltip(on -> Tooltip.create(Component.translatable("cartographers_atlas.settings." + key + ".tooltip")))
				.create(panelX + MARGIN, rowY(), INNER, 20, Component.translatable("cartographers_atlas.settings." + key), (button, on) -> {
					set.accept(on);
					Settings.INSTANCE.save();
				}));
		rows++;
	}

	private int rowY() {
		return panelY + FIRST_ROW + rows * ROW;
	}

	@Override
	public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
		if (parent != null) {
			// The map, dimmed like the game's menus dim the world; depth cleared so none of it shows through.
			if (parent instanceof WorldMapScreen map) map.renderBackdrop(g, partialTick);
			else parent.render(g, -1, -1, partialTick);
			g.flush();
			WorldMapScreen.clearDepth();
			g.fill(0, 0, width, height, 0x90101010);
		} else {
			super.renderBackground(g, mouseX, mouseY, partialTick);
		}
		BlankPanel.draw(g, panelX, panelY, PANEL_WIDTH, panelHeight);
		g.drawString(font, title, panelX + (PANEL_WIDTH - font.width(title)) / 2, panelY + TITLE_ROW, BlankPanel.TEXT_COLOR, false);
	}

	@Override
	public void onClose() {
		minecraft.setScreen(parent);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
