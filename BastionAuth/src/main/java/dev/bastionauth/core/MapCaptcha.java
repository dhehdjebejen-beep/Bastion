package dev.bastionauth.core;

import net.minecraft.block.MapColor;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.MapIdComponent;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.map.MapState;
import net.minecraft.network.packet.s2c.play.MapUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.ScreenHandlerSlotUpdateS2CPacket;
import net.minecraft.network.packet.s2c.play.UpdateSelectedSlotS2CPacket;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Virtual 128x128 map-based captcha sent purely via packets without allocating
 * world map IDs or writing {@code map_*.dat} files to disk.
 */
public final class MapCaptcha {

    public static final int SIZE = 128;
    public static final String ALPHABET = "23456789ABCEHKMNPSTX";
    private static final SecureRandom RNG = new SecureRandom();

    /** 5x7 bold bitmap glyphs for unambiguous characters. */
    private static final Map<Character, String[]> FONT = Map.ofEntries(
            Map.entry('2', new String[]{"01110", "10001", "00001", "00110", "01000", "10000", "11111"}),
            Map.entry('3', new String[]{"11110", "00001", "00001", "01110", "00001", "00001", "11110"}),
            Map.entry('4', new String[]{"00010", "00110", "01010", "10010", "11111", "00010", "00010"}),
            Map.entry('5', new String[]{"11111", "10000", "11110", "00001", "00001", "10001", "01110"}),
            Map.entry('6', new String[]{"01110", "10000", "10000", "11110", "10001", "10001", "01110"}),
            Map.entry('7', new String[]{"11111", "00001", "00010", "00100", "01000", "01000", "01000"}),
            Map.entry('8', new String[]{"01110", "10001", "10001", "01110", "10001", "10001", "01110"}),
            Map.entry('9', new String[]{"01110", "10001", "10001", "01111", "00001", "00001", "01110"}),
            Map.entry('A', new String[]{"01110", "10001", "10001", "11111", "10001", "10001", "10001"}),
            Map.entry('B', new String[]{"11110", "10001", "10001", "11110", "10001", "10001", "11110"}),
            Map.entry('C', new String[]{"01110", "10001", "10000", "10000", "10000", "10001", "01110"}),
            Map.entry('E', new String[]{"11111", "10000", "10000", "11110", "10000", "10000", "11111"}),
            Map.entry('H', new String[]{"10001", "10001", "10001", "11111", "10001", "10001", "10001"}),
            Map.entry('K', new String[]{"10001", "10010", "10100", "11000", "10100", "10010", "10001"}),
            Map.entry('M', new String[]{"10001", "11011", "10101", "10101", "10001", "10001", "10001"}),
            Map.entry('N', new String[]{"10001", "11001", "10101", "10011", "10001", "10001", "10001"}),
            Map.entry('P', new String[]{"11110", "10001", "10001", "11110", "10000", "10000", "10000"}),
            Map.entry('S', new String[]{"01111", "10000", "10000", "01110", "00001", "00001", "11110"}),
            Map.entry('T', new String[]{"11111", "00100", "00100", "00100", "00100", "00100", "00100"}),
            Map.entry('X', new String[]{"10001", "10001", "01010", "00100", "01010", "10001", "10001"})
    );

    private MapCaptcha() {}

    public static String generateCode(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(ALPHABET.charAt(RNG.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    public static int virtualMapId(UUID uuid) {
        int h = uuid == null ? 0 : Math.abs(uuid.hashCode() % 5000);
        return -10_000 - h;
    }

    public static byte[] render(String code, int variant) {
        byte[] colors = new byte[SIZE * SIZE];

        // 3 high-contrast map palettes: cream/ink, navy/yellow, slate/white
        byte bg, fg, noise, lineCol;
        switch (Math.floorMod(variant, 3)) {
            case 1 -> {
                bg = MapColor.BLUE.getRenderColorByte(MapColor.Brightness.LOW);
                fg = MapColor.YELLOW.getRenderColorByte(MapColor.Brightness.HIGH);
                noise = MapColor.LIGHT_BLUE.getRenderColorByte(MapColor.Brightness.LOW);
                lineCol = MapColor.GOLD.getRenderColorByte(MapColor.Brightness.NORMAL);
            }
            case 2 -> {
                bg = MapColor.DEEPSLATE_GRAY.getRenderColorByte(MapColor.Brightness.LOW);
                fg = MapColor.WHITE.getRenderColorByte(MapColor.Brightness.HIGH);
                noise = MapColor.GRAY.getRenderColorByte(MapColor.Brightness.NORMAL);
                lineCol = MapColor.CYAN.getRenderColorByte(MapColor.Brightness.HIGH);
            }
            default -> {
                bg = MapColor.PALE_YELLOW.getRenderColorByte(MapColor.Brightness.HIGH);
                fg = MapColor.BLACK.getRenderColorByte(MapColor.Brightness.NORMAL);
                noise = MapColor.STONE_GRAY.getRenderColorByte(MapColor.Brightness.NORMAL);
                lineCol = MapColor.DARK_RED.getRenderColorByte(MapColor.Brightness.NORMAL);
            }
        }

        // Fill background with light checker/speckle noise
        for (int y = 0; y < SIZE; y++) {
            for (int x = 0; x < SIZE; x++) {
                colors[y * SIZE + x] = (RNG.nextInt(14) == 0) ? noise : bg;
            }
        }

        // Border frame
        for (int i = 2; i < SIZE - 2; i++) {
            colors[2 * SIZE + i] = lineCol;
            colors[(SIZE - 3) * SIZE + i] = lineCol;
            colors[i * SIZE + 2] = lineCol;
            colors[i * SIZE + (SIZE - 3)] = lineCol;
        }

        // Draw 4 large characters (scale 4 => 20x28 px each)
        int scale = 4;
        int startX = 12;
        int stepX = 27;
        for (int idx = 0; idx < code.length(); idx++) {
            char ch = Character.toUpperCase(code.charAt(idx));
            String[] rows = FONT.get(ch);
            if (rows == null) continue;
            int baseX = startX + idx * stepX + RNG.nextInt(3) - 1;
            int baseY = 44 + RNG.nextInt(17) - 8;
            int shear = RNG.nextInt(3) - 1; // -1, 0, +1 horizontal drift per 2 rows
            for (int r = 0; r < 7; r++) {
                String row = rows[r];
                int dxShear = (r - 3) * shear / 2;
                for (int c = 0; c < 5; c++) {
                    if (row.charAt(c) != '1') continue;
                    for (int sy = 0; sy < scale; sy++) {
                        int py = baseY + r * scale + sy;
                        if (py < 4 || py >= SIZE - 4) continue;
                        for (int sx = 0; sx < scale; sx++) {
                            int px = baseX + c * scale + sx + dxShear;
                            if (px < 4 || px >= SIZE - 4) continue;
                            colors[py * SIZE + px] = fg;
                        }
                    }
                }
            }
        }

        // 2 thin distracting lines across the canvas
        for (int l = 0; l < 2; l++) {
            int y0 = 25 + RNG.nextInt(78);
            int y1 = 25 + RNG.nextInt(78);
            drawLine(colors, 8, y0, SIZE - 9, y1, lineCol);
        }

        return colors;
    }

    private static void drawLine(byte[] colors, int x0, int y0, int x1, int y1, byte col) {
        int steps = Math.max(Math.abs(x1 - x0), Math.abs(y1 - y0));
        if (steps == 0) return;
        for (int i = 0; i <= steps; i++) {
            int x = x0 + (x1 - x0) * i / steps;
            int y = y0 + (y1 - y0) * i / steps;
            if (x >= 3 && x < SIZE - 3 && y >= 3 && y < SIZE - 3) {
                colors[y * SIZE + x] = col;
            }
        }
    }

    public static void sendVirtualMap(ServerPlayerEntity player, String code, int variant, String title) {
        if (player == null || player.networkHandler == null) return;
        SpectatorGate.showMapCaptcha(player);
        byte[] colors = render(code, variant);
        int idVal = virtualMapId(player.getUuid());
        MapIdComponent mapId = new MapIdComponent(idVal);

        MapUpdateS2CPacket mapPkt = new MapUpdateS2CPacket(
                mapId,
                (byte) 0,
                true,
                List.of(),
                new MapState.UpdateData(0, 0, SIZE, SIZE, colors)
        );
        ItemStack stack = new ItemStack(Items.FILLED_MAP);
        stack.set(DataComponentTypes.MAP_ID, mapId);
        stack.set(DataComponentTypes.CUSTOM_NAME, Text.literal(title));

        var handler = player.playerScreenHandler;
        player.networkHandler.sendPacket(new UpdateSelectedSlotS2CPacket(0));
        player.networkHandler.sendPacket(new ScreenHandlerSlotUpdateS2CPacket(
                handler.syncId, handler.getRevision(), InventoryMask.HOTBAR_START, stack));
        ChatGate.packet(player, mapPkt);
    }

    /** Renders a 128x128 map byte array into a scaled PNG file (for automated tests & inspection). */
    public static void writePreviewPng(byte[] colors, Path out, int zoom) throws IOException {
        int z = Math.max(1, zoom);
        BufferedImage img = new BufferedImage(SIZE * z, SIZE * z, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < SIZE; y++) {
            for (int x = 0; x < SIZE; x++) {
                int argb = MapColor.getRenderColor(colors[y * SIZE + x] & 0xFF);
                int rgb = argb & 0xFFFFFF;
                for (int dy = 0; dy < z; dy++) {
                    for (int dx = 0; dx < z; dx++) {
                        img.setRGB(x * z + dx, y * z + dy, rgb);
                    }
                }
            }
        }
        ImageIO.write(img, "png", out.toFile());
    }
}
