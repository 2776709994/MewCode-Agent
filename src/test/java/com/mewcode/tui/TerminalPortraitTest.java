package com.mewcode.tui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class TerminalPortraitTest {
    @Test
    void usesTheConfiguredViewportWithoutChangingTheSource(@TempDir Path dir) throws Exception {
        var image = new BufferedImage(64, 32, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setColor(Color.RED);
            graphics.fillRect(0, 0, 32, 32);
            graphics.setColor(Color.BLUE);
            graphics.fillRect(32, 0, 32, 32);
        } finally {
            graphics.dispose();
        }
        Path source = dir.resolve("startup-portrait.png");
        assertTrue(ImageIO.write(image, "png", source.toFile()));
        byte[] before = Files.readAllBytes(source);
        Files.writeString(dir.resolve("startup-portrait.properties"), "crop=32,0,32,32\n");

        var imagePortrait = TerminalPortrait.load(dir);
        var portrait = imagePortrait.fit(34, 18);
        assertTrue(imagePortrait.fit(58, 34).width() > portrait.width());
        assertTrue(imagePortrait.fit(58, 34).color().size() > portrait.color().size());
        assertEquals(34, portrait.width());
        assertEquals(17, portrait.color().size());
        assertEquals(17, portrait.monochrome().size());
        for (var row : portrait.color()) {
            assertTrue(row.contains("\033[38;2;0;0;255m"));
            assertFalse(row.contains("255;0;0m"));
            assertEquals(34, row.replaceAll("\033\\[[0-9;]*m", "").length());
        }
        assertTrue(portrait.monochrome().stream().allMatch(row -> row.length() == 34 && !row.contains("\033")));
        assertArrayEquals(before, Files.readAllBytes(source));
    }

    @Test
    void paintsOnlyOpaqueQuadrantsAtTheSilhouette(@TempDir Path dir) throws Exception {
        var image = new BufferedImage(68, 34, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0xffff00ff);
        assertTrue(ImageIO.write(image, "png", dir.resolve("startup-portrait.png").toFile()));
        var portrait = TerminalPortrait.load(dir).fit(34, 18);
        String first = portrait.color().getFirst();
        assertTrue(first.startsWith("\033[38;2;255;0;255m▘"));
        assertFalse(first.contains("\033[48;2;"));
    }

    @Test
    void missingOrOutOfBoundsPortraitUsesTextFallback(@TempDir Path dir) throws Exception {
        assertTrue(TerminalPortrait.load(dir).fit(58, 34).color().isEmpty());
        var image = new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB);
        assertTrue(ImageIO.write(image, "png", dir.resolve("startup-portrait.png").toFile()));
        Files.writeString(dir.resolve("startup-portrait.properties"), "crop=3,3,5,5\n");
        assertTrue(TerminalPortrait.load(dir).fit(58, 34).color().isEmpty());
    }
}
