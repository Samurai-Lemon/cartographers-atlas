package com.samurailemon.worldmap;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ImageButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.WidgetSprites;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Player;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.List;

/**
 * Every waypoint of this world and dimension, laid out like the recipe book: a page of waypoint
 * buttons (nearest first), the recipe book's arrows to turn pages, and, for the one picked, its
 * position and buttons to show it on the map, hide or show it, edit it, delete it, or teleport to
 * it (when allowed: see {@link WaypointTeleport}). All on the
 * game's blank GUI panel ({@link BlankPanel}) with its own buttons. Drawn over the map (dimmed), and
 * returns to it.
 */
final class WaypointListScreen extends Screen {
	private static final int PANEL_WIDTH = 400, MARGIN = 10, INNER = PANEL_WIDTH - 2 * MARGIN, GAP = 4;
	/** Waypoints per page, as columns by rows of buttons. */
	private static final int COLUMNS = 2, ROWS = 5, PER_PAGE = COLUMNS * ROWS;
	/** Rows, from the panel's top edge. */
	private static final int TITLE_ROW = 10, GRID_TOP = 26, PAGE_ROW = GRID_TOP + ROWS * (20 + GAP) + 2, DETAIL_ROW = PAGE_ROW + 24,
			ACTION_ROW = DETAIL_ROW + 14, DONE_ROW = ACTION_ROW + 26;
	private static final int PANEL_HEIGHT = DONE_ROW + 20 + MARGIN;
	/** The recipe book's page arrows, and their size. */
	private static final WidgetSprites FORWARD = new WidgetSprites(ResourceLocation.withDefaultNamespace("recipe_book/page_forward"),
			ResourceLocation.withDefaultNamespace("recipe_book/page_forward_highlighted"));
	private static final WidgetSprites BACKWARD = new WidgetSprites(ResourceLocation.withDefaultNamespace("recipe_book/page_backward"),
			ResourceLocation.withDefaultNamespace("recipe_book/page_backward_highlighted"));
	private static final int ARROW_WIDTH = 12, ARROW_HEIGHT = 17;
	/** Secondary text (position, distance), lighter than the panel's own text. */
	private static final int DETAIL = 0xFF6B6B6B;

	/** The map this was opened over, or null when opened while playing (its key). */
	@Nullable private final WorldMapScreen map;
	private int panelX, panelY;
	/** The page shown, and the waypoint picked; both kept while editing one. */
	private int page;
	@Nullable private Waypoints.Waypoint selected;

	WaypointListScreen(@Nullable WorldMapScreen map) {
		super(Component.translatable("cartographers_atlas.waypoints.title"));
		this.map = map;
	}

	/** All waypoints, nearest the player first. */
	private List<Waypoints.Waypoint> sorted() {
		Player player = minecraft.player;
		return Waypoints.INSTANCE.all().stream()
				.sorted(Comparator.comparingDouble(w -> player == null ? 0 : player.distanceToSqr(w.x + 0.5, w.y, w.z + 0.5)))
				.toList();
	}

	@Override
	protected void init() {
		panelX = (width - PANEL_WIDTH) / 2;
		panelY = (height - PANEL_HEIGHT) / 2;
		int left = panelX + MARGIN;
		List<Waypoints.Waypoint> waypoints = sorted();
		if (selected != null && !waypoints.contains(selected)) selected = null;
		int pages = Math.max(1, (waypoints.size() + PER_PAGE - 1) / PER_PAGE);
		page = Math.min(page, pages - 1);

		// This page's waypoints, a button each.
		int columnWidth = (INNER - (COLUMNS - 1) * GAP) / COLUMNS;
		for (int i = 0; i < PER_PAGE; i++) {
			int index = page * PER_PAGE + i;
			if (index >= waypoints.size()) break;
			Waypoints.Waypoint waypoint = waypoints.get(index);
			int column = i % COLUMNS, row = i / COLUMNS;
			addRenderableWidget(new WaypointButton(left + column * (columnWidth + GAP), panelY + GRID_TOP + row * (20 + GAP), columnWidth,
					waypoint));
		}

		// The recipe book's arrows, either side of the page number; only where there's a page to go to.
		int middle = width / 2;
		if (page > 0) {
			addRenderableWidget(new ImageButton(middle - 40 - ARROW_WIDTH, panelY + PAGE_ROW, ARROW_WIDTH, ARROW_HEIGHT, BACKWARD, b -> turn(-1),
					Component.translatable("cartographers_atlas.waypoints.previous")));
		}
		if (page < pages - 1) {
			addRenderableWidget(new ImageButton(middle + 40, panelY + PAGE_ROW, ARROW_WIDTH, ARROW_HEIGHT, FORWARD, b -> turn(1),
					Component.translatable("cartographers_atlas.waypoints.next")));
		}

		// What to do with the picked waypoint.
		int actionWidth = (INNER - 4 * GAP) / 5;
		Button show = Button.builder(Component.translatable("cartographers_atlas.waypoints.show"), b -> {
			if (selected == null) return;
			if (map != null) {
				map.centerOn(selected.x + 0.5, selected.y, selected.z + 0.5);
				onClose();
			} else {
				// Opened while playing: open the map on it.
				WorldMapScreen opened = new WorldMapScreen();
				minecraft.setScreen(opened);
				opened.centerOn(selected.x + 0.5, selected.y, selected.z + 0.5);
			}
		}).bounds(left, panelY + ACTION_ROW, actionWidth, 20).build();
		Button visibility = Button.builder(visibilityLabel(), b -> {
			if (selected == null) return;
			selected.hidden = !selected.hidden;
			Waypoints.INSTANCE.changed();
			b.setMessage(visibilityLabel());
		}).bounds(left + actionWidth + GAP, panelY + ACTION_ROW, actionWidth, 20).build();
		Button edit = Button.builder(Component.translatable("cartographers_atlas.waypoints.edit"), b -> {
			if (selected != null) minecraft.setScreen(WaypointEditScreen.edit(this, selected));
		}).bounds(left + 2 * (actionWidth + GAP), panelY + ACTION_ROW, actionWidth, 20).build();
		Button delete = Button.builder(Component.translatable("cartographers_atlas.waypoint.delete"), b -> {
			if (selected == null) return;
			Waypoints.INSTANCE.remove(selected);
			selected = null;
			rebuildWidgets();
		}).bounds(left + 3 * (actionWidth + GAP), panelY + ACTION_ROW, actionWidth, 20).build();
		// Teleporting, for players allowed to (see WaypointTeleport); then back to the game to see where they landed.
		Button teleport = Button.builder(Component.translatable("cartographers_atlas.waypoints.teleport"), b -> {
			if (selected == null) return;
			WaypointTeleport.teleport(minecraft, selected);
			minecraft.setScreen(null);
		}).bounds(left + 4 * (actionWidth + GAP), panelY + ACTION_ROW, actionWidth, 20).build();
		for (Button button : List.of(show, visibility, edit, delete, teleport)) {
			button.active = selected != null;
			addRenderableWidget(button);
		}
		if (!WaypointTeleport.allowed(minecraft)) {
			teleport.active = false;
			teleport.setTooltip(Tooltip.create(Component.translatable("cartographers_atlas.waypoints.teleport.denied")));
		}

		addRenderableWidget(Button.builder(Component.translatable("gui.done"), b -> onClose())
				.bounds(middle - 60, panelY + DONE_ROW, 120, 20).build());
	}

	private void turn(int pages) {
		page += pages;
		rebuildWidgets();
	}

	private Component visibilityLabel() {
		return Component.translatable(selected != null && selected.hidden ? "cartographers_atlas.waypoints.hidden" : "cartographers_atlas.waypoints.shown");
	}

	@Override
	public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
		// The map alone (it keeps drawing), dimmed like the game's menus dim the world; or, opened while
		// playing, the world itself, as any menu shows it.
		if (map != null) {
			map.renderBackdrop(g, partialTick);
			g.fill(0, 0, width, height, 0x90101010);
		} else {
			super.renderBackground(g, mouseX, mouseY, partialTick);
		}
		BlankPanel.draw(g, panelX, panelY, PANEL_WIDTH, PANEL_HEIGHT);
		g.drawString(font, title, (width - font.width(title)) / 2, panelY + TITLE_ROW, BlankPanel.TEXT_COLOR, false);

		List<Waypoints.Waypoint> waypoints = sorted();
		int pages = Math.max(1, (waypoints.size() + PER_PAGE - 1) / PER_PAGE);
		if (waypoints.isEmpty()) {
			Component empty = Component.translatable("cartographers_atlas.waypoints.empty");
			g.drawString(font, empty, (width - font.width(empty)) / 2, panelY + GRID_TOP + ROWS * 12 - 4, DETAIL, false);
		} else {
			// The page number between the arrows, as the recipe book shows it.
			String number = (page + 1) + "/" + pages;
			g.drawString(font, number, (width - font.width(number)) / 2, panelY + PAGE_ROW + 5, BlankPanel.TEXT_COLOR, false);
		}

		// The picked waypoint's position and distance, or a hint to pick one.
		Component detail;
		if (selected != null) {
			String where = selected.name;
			if (!WorldMapScreen.coordinatesHidden()) where += "  ·  " + selected.x + ", " + selected.y + ", " + selected.z;
			Player player = minecraft.player;
			if (player != null) where += "  ·  " + distance(player, selected) + " m";
			detail = Component.literal(where);
		} else {
			detail = Component.translatable("cartographers_atlas.waypoints.pick");
		}
		g.drawString(font, detail, (width - font.width(detail)) / 2, panelY + DETAIL_ROW, DETAIL, false);
	}

	private static int distance(Player player, Waypoints.Waypoint waypoint) {
		return (int) Math.sqrt(player.distanceToSqr(waypoint.x + 0.5, waypoint.y, waypoint.z + 0.5));
	}

	@Override
	public void onClose() {
		minecraft.setScreen(map);
	}

	@Override
	public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
		// Its key closes it again.
		if (WorldMap.WAYPOINTS.matches(keyCode, scanCode)) {
			onClose();
			return true;
		}
		return super.keyPressed(keyCode, scanCode, modifiers);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	/**
	 * A waypoint on the page: the game's button, showing the waypoint's color, its name and how far
	 * away it is. Clicking picks it; the picked one stays lit.
	 */
	private final class WaypointButton extends Button {
		private final Waypoints.Waypoint waypoint;

		WaypointButton(int x, int y, int width, Waypoints.Waypoint waypoint) {
			super(x, y, width, 20, Component.literal(waypoint.name), b -> {}, DEFAULT_NARRATION);
			this.waypoint = waypoint;
		}

		@Override
		public void onPress() {
			selected = waypoint;
			rebuildWidgets();
		}

		@Override
		public boolean isHoveredOrFocused() {
			return super.isHoveredOrFocused() || waypoint == selected;
		}

		@Override
		public void renderString(GuiGraphics g, Font font, int color) {
			int x = getX(), y = getY();
			net.minecraft.resources.ResourceLocation icon = waypoint.iconTexture();
			if (icon != null) {
				// The adding mod's own marker (such as a signpost), 8 pixels square, where the color square sits.
				g.blit(icon, x + 6, y + 6, 8, 8, 0, 0, 1, 1, 1, 1);
			} else {
				g.fill(x + 5, y + 5, x + 15, y + 15, 0xFF000000);
				g.fill(x + 6, y + 6, x + 14, y + 14, 0xFF000000 | waypoint.color);
			}
			Player player = minecraft.player;
			String distance = player == null ? "" : distance(player, waypoint) + " m";
			int distanceWidth = font.width(distance);
			// The name, cut short with "..." if it would run into the distance.
			int room = getWidth() - 20 - distanceWidth - 10;
			String name = waypoint.name;
			if (font.width(name) > room) name = font.plainSubstrByWidth(name, room - font.width("...")) + "...";
			g.drawString(font, name, x + 20, y + 6, waypoint.hidden ? 0xFFA0A0A0 : color);
			g.drawString(font, distance, x + getWidth() - 6 - distanceWidth, y + 6, 0xFFA0A0A0);
		}
	}
}
