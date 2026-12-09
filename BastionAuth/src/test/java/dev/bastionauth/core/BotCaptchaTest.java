package dev.bastionauth.core;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class BotCaptchaTest {

    @Test
    void guiCaptchaLayoutHasUniqueTargetAndNoDuplicates() {
        assertTrue(GuiCaptcha.categoryCount() >= 30);
        for (int i = 0; i < 20; i++) {
            int[] layout = GuiCaptcha.pickLayoutIndices();
            assertEquals(28, layout.length);
            int targetSlot = layout[27];
            assertTrue(targetSlot >= 0 && targetSlot < 27);
            int targetCat = layout[targetSlot];
            Set<Integer> seen = new HashSet<>();
            int targetCount = 0;
            for (int s = 0; s < 27; s++) {
                if (layout[s] == targetCat) targetCount++;
                seen.add(layout[s]);
            }
            assertEquals(1, targetCount, "Target category must appear exactly once");
            assertEquals(27, seen.size(), "All 27 slots must come from distinct categories");
        }
    }

    @Test
    void mapCaptchaGeneratesUnambiguousCodeAndRenders128x128() throws Exception {
        String code = MapCaptcha.generateCode(4);
        assertEquals(4, code.length());
        for (char c : code.toCharArray()) {
            assertTrue(MapCaptcha.ALPHABET.indexOf(c) >= 0);
        }
        assertTrue(MapCaptcha.virtualMapId(UUID.randomUUID()) < 0);

        byte[] bytes = MapCaptcha.render("K7M4", 0);
        assertEquals(128 * 128, bytes.length);

        Path preview = Path.of("build", "captcha_preview.png");
        if (Files.isDirectory(preview.getParent())) {
            MapCaptcha.writePreviewPng(bytes, preview, 3);
            assertTrue(Files.size(preview) > 500);
        }
    }
}
