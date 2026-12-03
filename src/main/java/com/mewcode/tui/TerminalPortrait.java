package com.mewcode.tui;

import javax.imageio.ImageIO;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

final class TerminalPortrait {
    record Rows(int width, List<String> color, List<String> monochrome) {}
    private static final Rows EMPTY_ROWS = new Rows(0, List.of(), List.of());
    private static final TerminalPortrait EMPTY = new TerminalPortrait(List.of());
    private static final int MAX_SOURCE_PIXELS = 16_000_000;
    private static final String RESET = "\033[0m";
    // Each bit represents one quadrant in reading order.
    private static final String QUADRANTS = " ▘▝▀▖▌▞▛▗▚▐▜▄▙▟█";
    private final List<Rows> sizes;

    private TerminalPortrait(List<Rows> sizes) {
        this.sizes = sizes;
    }

    Rows fit(int columns, int lines) {
        for (var rows : sizes.reversed()) {
            if (rows.width() <= columns && rows.color().size() <= lines) return rows;
        }
        return EMPTY_ROWS;
    }

    static TerminalPortrait load() {
        Path workspace = Path.of(System.getProperty("user.dir"), ".mewcode");
        if (Files.isRegularFile(workspace.resolve("startup-portrait.png"))) return load(workspace);
        return load(Path.of(System.getProperty("user.home"), ".mewcode"));
    }

    static TerminalPortrait load(Path settings) {
        Path file = settings.resolve("startup-portrait.png");
        if (!Files.isRegularFile(file)) return EMPTY;
        try (var input = ImageIO.createImageInputStream(file.toFile())) {
            if (input == null) return EMPTY;
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return EMPTY;
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if ((long) width * height > MAX_SOURCE_PIXELS) return EMPTY;
                var crop = viewport(settings, width, height);
                BufferedImage source = reader.read(0);
                return new TerminalPortrait(List.of(
                        render(source, crop, 26, 12),
                        render(source, crop, 34, 18),
                        render(source, crop, 48, 27),
                        render(source, crop, 58, 34)));
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException e) {
            return EMPTY;
        }
    }

    private static Rectangle viewport(Path settings, int width, int height) throws IOException {
        Path file = settings.resolve("startup-portrait.properties");
        var full = new Rectangle(width, height);
        if (!Files.isRegularFile(file)) return full;
        Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(file)) {
            properties.load(reader);
        }
        String raw = properties.getProperty("crop");
        if (raw == null || raw.isBlank()) return full;
        String[] parts = raw.split("\\s*,\\s*");
        if (parts.length != 4) throw new IllegalArgumentException("crop needs four values");
        var crop = new Rectangle(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]),
                Integer.parseInt(parts[2]), Integer.parseInt(parts[3]));
        if (!full.contains(crop)) throw new IllegalArgumentException("crop is outside the image");
        return crop;
    }

    private static Rows render(BufferedImage source, Rectangle crop, int maxColumns, int maxLines) {
        double scale = Math.min((double) maxColumns / crop.width, 2.0 * maxLines / crop.height);
        int columns = Math.max(1, (int) Math.round(crop.width * scale));
        int lines = Math.max(1, (int) Math.round(crop.height * scale / 2));
        var color = new ArrayList<String>(lines);
        var mono = new ArrayList<String>(lines);
        int[] pixels = new int[4];

        for (int y = 0; y < lines; y++) {
            var row = new StringBuilder();
            var grayscale = new StringBuilder();
            for (int x = 0; x < columns; x++) {
                int visible = 0;
                for (int q = 0; q < pixels.length; q++) {
                    pixels[q] = sample(source, crop, columns * 2, lines * 2, x * 2 + q % 2, y * 2 + q / 2);
                    if (pixels[q] >= 0) visible |= 1 << q;
                }
                if (visible == 0) {
                    row.append(' ');
                    grayscale.append(' ');
                    continue;
                }
                int mean = average(pixels, visible);
                if (visible != 15 || (pixels[0] == pixels[1] && pixels[0] == pixels[2] && pixels[0] == pixels[3])) {
                    row.append(foreground(mean)).append(QUADRANTS.charAt(visible)).append(RESET);
                } else {
                    paintQuadrants(row, pixels);
                }
                grayscale.append(visible < 15 ? QUADRANTS.charAt(visible) : "█▓▒░ ".charAt(luminance(mean) / 52));
            }
            color.add(row.toString());
            mono.add(grayscale.toString());
        }
        return new Rows(columns, List.copyOf(color), List.copyOf(mono));
    }

    private static void paintQuadrants(StringBuilder row, int[] pixels) {
        int bestMask = 1;
        int bestForeground = 0;
        int bestBackground = 0;
        int bestError = Integer.MAX_VALUE;
        // Testing masks 8–14 would repeat the same splits with the two colors swapped.
        for (int mask = 1; mask < 8; mask++) {
            int foreground = average(pixels, mask);
            int background = average(pixels, 15 ^ mask);
            int error = 0;
            for (int q = 0; q < pixels.length; q++) {
                error += distance(pixels[q], (mask & (1 << q)) == 0 ? background : foreground);
            }
            if (error < bestError) {
                bestMask = mask;
                bestError = error;
                bestForeground = foreground;
                bestBackground = background;
            }
        }
        row.append(foreground(bestForeground)).append("\033[48;2;").append(rgb(bestBackground)).append('m')
                .append(QUADRANTS.charAt(bestMask)).append(RESET);
    }

    private static int average(int[] pixels, int mask) {
        int red = 0, green = 0, blue = 0;
        int count = Integer.bitCount(mask);
        for (int q = 0; q < pixels.length; q++) {
            if ((mask & (1 << q)) == 0) continue;
            red += (pixels[q] >>> 16) & 255;
            green += (pixels[q] >>> 8) & 255;
            blue += pixels[q] & 255;
        }
        return ((red / count) << 16) | ((green / count) << 8) | (blue / count);
    }

    private static int distance(int first, int second) {
        int red = (first >>> 16) - (second >>> 16);
        int green = ((first >>> 8) & 255) - ((second >>> 8) & 255);
        int blue = (first & 255) - (second & 255);
        return red * red + green * green + blue * blue;
    }

    private static int sample(BufferedImage source, Rectangle crop, int width, int height, int x, int y) {
        int left = crop.x + x * crop.width / width;
        int top = crop.y + y * crop.height / height;
        int right = Math.max(left + 1, crop.x + (x + 1) * crop.width / width);
        int bottom = Math.max(top + 1, crop.y + (y + 1) * crop.height / height);
        long alpha = 0, red = 0, green = 0, blue = 0;
        for (int py = top; py < bottom; py++) {
            for (int px = left; px < right; px++) {
                int pixel = source.getRGB(px, py);
                int weight = pixel >>> 24;
                alpha += weight;
                red += weight * ((pixel >>> 16) & 255);
                green += weight * ((pixel >>> 8) & 255);
                blue += weight * (pixel & 255);
            }
        }
        if (alpha < (long) (right - left) * (bottom - top) * 128) return -1;
        return ((int) (red / alpha) << 16) | ((int) (green / alpha) << 8) | (int) (blue / alpha);
    }

    private static int luminance(int rgb) {
        return (21 * ((rgb >>> 16) & 255) + 72 * ((rgb >>> 8) & 255) + 7 * (rgb & 255)) / 100;
    }

    private static String foreground(int rgb) {
        return "\033[38;2;" + rgb(rgb) + 'm';
    }

    private static String rgb(int color) {
        return ((color >>> 16) & 255) + ";" + ((color >>> 8) & 255) + ";" + (color & 255);
    }
}
