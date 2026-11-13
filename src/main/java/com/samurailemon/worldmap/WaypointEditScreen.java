package com.samurailemon.worldmap;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

/**
 * Adds a waypoint or edits one, on the game's blank GUI panel ({@link BlankPanel}) with its own
 * buttons and text fields: its name, position, color and whether it's hidden; existing ones can be
 * deleted. A wide panel: name across the top, then the position, then the color (a preview slot
 * and a {@link PixelColorSlider}) and visibility side by side, then the buttons in one row. Drawn over the screen it was opened from (dimmed), and
 * returns to it.
 */
final class WaypointEditScreen extends Screen {
	private static final int PANEL_WIDTH = 320, MARGIN = 10, INNER = PANEL_WIDTH - 2 * MARGIN, GAP = 6;
	/** Rows, from the panel's top edge. */
	private static final int TITLE_ROW = 10, NAME_LABEL = 26, NAME_FIELD = 36, COORD_LABEL = 62, COORD_FIELD = 72,
			COLOR_LABEL = 98, COLOR_ROW = 108;
	private static final int BUTTON_ROW = 136;
	private static final int PANEL_HEIGHT = BUTTON_ROW + 20 + MARGIN;
	private static final int COORD_WIDTH = (INNER - 2 * GAP) / 3, HIDDEN_WIDTH = 96;
	/** The preview of the chosen color: an inventory slot filled with it. */
	private static final ResourceLocation SLOT = ResourceLocation.withDefaultNamespace("container/slot");
	private static final int SLOT_SIZE = 18;

	@Nullable private final Screen parent;
	/** The waypoint being edited, or null when adding one. */
	@Nullable private final Waypoints.Waypoint existing;
	private final int startX, startY, startZ;

	private EditBox name, x, y, z;
	private int color;
	private boolean hidden;
	private Button save;
	private int panelX, panelY;

	/** Adds a waypoint at (x, y, z). */
	static WaypointEditScreen create(@Nullable Screen parent, int x, int y, int z) {
		return new WaypointEditScreen(parent, null, x, y, z);
	}

	static WaypointEditScreen edit(@Nullable Screen parent, Waypoints.Waypoint waypoint) {
		return new WaypointEditScreen(parent, waypoint, waypoint.x, waypoint.y, waypoint.z);
	}

	private WaypointEditScreen(@Nullable Screen parent, @Nullable Waypoints.Waypoint existing, int x, int y, int z) {
		super(Component.translatable(existing == null ? "cartographers_atlas.waypoint.new" : "cartographers_atlas.waypoint.edit"));
		this.parent = parent;
		this.existing = existing;
		startX = x;
		startY = y;
		startZ = z;
		color = existing != null ? existing.color : Waypoints.INSTANCE.nextColor();
		hidden = existing != null && existing.hidden;
	}

	@Override
	protected void init() {
		panelX = (width - PANEL_WIDTH) / 2;
		panelY = (height - PANEL_HEIGHT) / 2;
		int left = panelX + MARGIN;
		// Keep what was typed across a resize.
		String nameText = name != null ? name.getValue() : existing != null ? existing.name : Waypoints.INSTANCE.nextName();
		String xText = x != null ? x.getValue() : String.valueOf(startX);
		String yText = y != null ? y.getValue() : String.valueOf(startY);
		String zText = z != null ? z.getValue() : String.valueOf(startZ);

		name = new EditBox(font, left, panelY + NAME_FIELD, INNER, 20, Component.translatable("cartographers_atlas.waypoint.name"));
		name.setMaxLength(48);
		name.setValue(nameText);
		name.setResponder(text -> updateSave());
		addRenderableWidget(name);

		x = coordinate(left, xText, "X");
		y = coordinate(left + COORD_WIDTH + GAP, yText, "Y");
		z = coordinate(left + 2 * (COORD_WIDTH + GAP), zText, "Z");
		// Reduced Debug Info: the position is kept as picked, but not shown or typed.
		boolean showCoordinates = !WorldMapScreen.coordinatesHidden();
		x.visible = y.visible = z.visible = showCoordinates;

		// The preview slot first, then the slider beside it.
		int sliderX = left + SLOT_SIZE + GAP;
		addRenderableWidget(new PixelColorSlider(sliderX, panelY + COLOR_ROW, left + INNER - HIDDEN_WIDTH - GAP - sliderX, 20, color,
				picked -> color = picked));
		addRenderableWidget(Button.builder(hiddenLabel(), b -> {
			hidden = !hidden;
			b.setMessage(hiddenLabel());
		}).bounds(left + INNER - HIDDEN_WIDTH, panelY + COLOR_ROW, HIDDEN_WIDTH, 20).build());

		// Save and Cancel, and Delete when editing, sharing the bottom row.
		int buttons = existing != null ? 3 : 2;
		int buttonWidth = (INNER - (buttons - 1) * GAP) / buttons;
		save = addRenderableWidget(Button.builder(Component.translatable("cartographers_atlas.waypoint.save"), b -> save())
				.bounds(left, panelY + BUTTON_ROW, buttonWidth, 20).build());
		addRenderableWidget(Button.builder(Component.translatable("gui.cancel"), b -> onClose())
				.bounds(left + buttonWidth + GAP, panelY + BUTTON_ROW, buttonWidth, 20).build());
		if (existing != null) {
			addRenderableWidget(Button.builder(Component.translatable("cartographers_atlas.waypoint.delete"), b -> delete())
					.bounds(left + 2 * (buttonWidth + GAP), panelY + BUTTON_ROW, buttonWidth, 20).build());
		}
		setInitialFocus(name);
		updateSave();
	}

	private EditBox coordinate(int left, String value, String label) {
		EditBox box = new EditBox(font, left, panelY + COORD_FIELD, COORD_WIDTH, 20, Component.literal(label));
		box.setMaxLength(9);
		box.setFilter(text -> text.isEmpty() || text.equals("-") || text.matches("-?\\d{1,8}"));
		box.setValue(value);
		box.setResponder(text -> updateSave());
		return addRenderableWidget(box);
	}

	private Component hiddenLabel() {
		return Component.translatable(hidden ? "cartographers_atlas.waypoint.hidden.on" : "cartographers_atlas.waypoint.hidden.off");
	}

	@Override
	public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
		if (parent != null) {
			// The screen this came from (the map alone, or the list over it), dimmed like the game's menus dim
			// the world. Depth is cleared after it, so nothing of it (a tooltip, a button's text) shows through.
			if (parent instanceof WorldMapScreen map) map.renderBackdrop(g, partialTick);
			else parent.render(g, -1, -1, partialTick);
			g.flush();
			WorldMapScreen.clearDepth();
			g.fill(0, 0, width, height, 0x90101010);
		} else {
			super.renderBackground(g, mouseX, mouseY, partialTick);
		}
		BlankPanel.draw(g, panelX, panelY, PANEL_WIDTH, PANEL_HEIGHT);
		int left = panelX + MARGIN, text = BlankPanel.TEXT_COLOR;
		g.drawString(font, title, panelX + (PANEL_WIDTH - font.width(title)) / 2, panelY + TITLE_ROW, text, false);
		g.drawString(font, Component.translatable("cartographers_atlas.waypoint.name"), left, panelY + NAME_LABEL, text, false);
		if (x.visible) {
			g.drawString(font, "X", x.getX(), panelY + COORD_LABEL, text, false);
			g.drawString(font, "Y", y.getX(), panelY + COORD_LABEL, text, false);
			g.drawString(font, "Z", z.getX(), panelY + COORD_LABEL, text, false);
		}
		g.drawString(font, Component.translatable("cartographers_atlas.waypoint.color"), left, panelY + COLOR_LABEL, text, false);
		// The chosen color, in an inventory slot beside the slider.
		int sx = left, sy = panelY + COLOR_ROW + 1;
		g.blitSprite(SLOT, sx, sy, SLOT_SIZE, SLOT_SIZE);
		g.fill(sx + 1, sy + 1, sx + SLOT_SIZE - 1, sy + SLOT_SIZE - 1, 0xFF000000 | color);
	}

	private void updateSave() {
		if (save != null) save.active = !name.getValue().isBlank() && parse(x) != null && parse(y) != null && parse(z) != null;
	}

	@Nullable
	private static Integer parse(EditBox box) {
		try {
			return Integer.parseInt(box.getValue());
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private void save() {
		Integer px = parse(x), py = parse(y), pz = parse(z);
		if (px == null || py == null || pz == null || name.getValue().isBlank()) return;
		Waypoints.Waypoint waypoint = existing != null ? existing : new Waypoints.Waypoint();
		waypoint.name = name.getValue().strip();
		waypoint.x = px;
		waypoint.y = py;
		waypoint.z = pz;
		waypoint.color = color;
		waypoint.hidden = hidden;
		if (existing == null) {
			Waypoints.INSTANCE.add(waypoint);
			// Marking a new place: the cartography table's sound.
			minecraft.getSoundManager().play(net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(
					net.minecraft.sounds.SoundEvents.UI_CARTOGRAPHY_TABLE_TAKE_RESULT, 1));
		} else {
			Waypoints.INSTANCE.changed();
		}
		onClose();
	}

	private void delete() {
		if (existing != null) Waypoints.INSTANCE.remove(existing);
		onClose();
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
