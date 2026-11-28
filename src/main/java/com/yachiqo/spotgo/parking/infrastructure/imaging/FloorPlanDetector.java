package com.yachiqo.spotgo.parking.infrastructure.imaging;

import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

@Component
public class FloorPlanDetector {
    public static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final int MAX_PIXELS = 12_000_000;
    private static final int MAX_SPOTS = 250;

    public record Spot(String code, double x, double y, double width, double height) {}
    public record Detection(String contentType, List<Spot> spots) {}

    public Detection detect(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("Choose a PNG or JPEG image up to 10 MB.");
        }
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw invalidImage();
            var reader = readers.next();
            try {
                var contentType = switch (reader.getFormatName().toUpperCase(Locale.ROOT)) {
                    case "PNG" -> "image/png";
                    case "JPEG" -> "image/jpeg";
                    default -> throw invalidImage();
                };
                reader.setInput(input);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if ((long) width * height > MAX_PIXELS) {
                    throw new IllegalArgumentException("The floor plan must have at most 12 megapixels.");
                }
                var image = reader.read(0);
                byte[] visited = new byte[width * height];
                int[] scanline = new int[width];
                for (int y = 0; y < height; y++) {
                    image.getRGB(0, y, width, 1, scanline, 0, width);
                    for (int x = 0; x < width; x++) {
                        int pixel = scanline[x];
                        double gray = .299 * ((pixel >>> 16) & 255) + .587 * ((pixel >>> 8) & 255) + .114 * (pixel & 255);
                        visited[y * width + x] = (byte) (gray < 200 ? 1 : 0);
                    }
                }
                return new Detection(contentType, group(deduplicate(rectangles(visited, width, height)), width, height));
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            throw invalidImage();
        }
    }

    private static IllegalArgumentException invalidImage() {
        return new IllegalArgumentException("The floor plan must be a readable PNG or JPEG image.");
    }

    private record Rectangle(int x, int y, int width, int height) {
        int area() { return width * height; }
        double centerX() { return x + width / 2.0; }
        double centerY() { return y + height / 2.0; }
    }

    private List<Rectangle> rectangles(byte[] visited, int width, int height) {
        int[] queue = new int[visited.length];
        var spots = new ArrayList<Rectangle>();
        for (int start = 0; start < visited.length; start++) {
            if (visited[start] != 0) continue;
            queue[0] = start;
            visited[start] = 1;
            int end = 1;
            int minX = start % width, maxX = minX, minY = start / width, maxY = minY;
            for (int head = 0; head < end; head++) {
                int index = queue[head], x = index % width, y = index / width;
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x);
                minY = Math.min(minY, y);
                maxY = Math.max(maxY, y);
                if (x > 0) end = enqueue(index - 1, visited, queue, end);
                if (x + 1 < width) end = enqueue(index + 1, visited, queue, end);
                if (y > 0) end = enqueue(index - width, visited, queue, end);
                if (y + 1 < height) end = enqueue(index + width, visited, queue, end);
            }
            var rect = new Rectangle(minX, minY, maxX - minX, maxY - minY);
            if (rect.area() < visited.length * .004 || rect.area() > visited.length * .12) continue;
            double aspect = (double) rect.width() / rect.height();
            if (aspect < .3 || aspect > 2 || end / (double) rect.area() < .6) continue;
            spots.add(rect);
        }
        return spots;
    }

    private int enqueue(int index, byte[] visited, int[] queue, int end) {
        if (visited[index] != 0) return end;
        visited[index] = 1;
        queue[end] = index;
        return end + 1;
    }

    private List<Rectangle> deduplicate(List<Rectangle> spots) {
        var kept = new ArrayList<Rectangle>();
        spots.sort(Comparator.comparingInt(Rectangle::area));
        for (var spot : spots) {
            if (kept.stream().anyMatch(other -> overlap(spot, other) > .5)) continue;
            kept.add(spot);
        }
        return kept;
    }

    private double overlap(Rectangle a, Rectangle b) {
        int width = Math.max(0, Math.min(a.x() + a.width(), b.x() + b.width()) - Math.max(a.x(), b.x()));
        int height = Math.max(0, Math.min(a.y() + a.height(), b.y() + b.height()) - Math.max(a.y(), b.y()));
        int intersection = width * height;
        return (double) intersection / (a.area() + b.area() - intersection);
    }

    private List<Spot> group(List<Rectangle> spots, int width, int height) {
        if (spots.isEmpty()) return List.of();
        if (spots.size() > MAX_SPOTS) throw new IllegalArgumentException("Use at most 250 spots per floor plan.");
        double tolerance = spots.stream().mapToInt(Rectangle::height).average().orElseThrow() / 2;
        spots.sort(Comparator.comparingDouble(Rectangle::centerY));
        var rows = new ArrayList<List<Rectangle>>();
        var row = new ArrayList<Rectangle>();
        for (var spot : spots) {
            if (!row.isEmpty() && Math.abs(row.stream().mapToDouble(Rectangle::centerY).average().orElseThrow() - spot.centerY()) >= tolerance) {
                rows.add(row);
                row = new ArrayList<>();
            }
            row.add(spot);
        }
        rows.add(row);
        var result = new ArrayList<Spot>();
        for (int i = 0; i < rows.size(); i++) {
            var sorted = rows.get(i);
            sorted.sort(Comparator.comparingDouble(Rectangle::centerX));
            double columnWidth = width / 8.0;
            double spacing = Double.POSITIVE_INFINITY;
            for (int j = 1; j < sorted.size(); j++) {
                spacing = Math.min(spacing, sorted.get(j).centerX() - sorted.get(j - 1).centerX());
            }
            double step = Double.isFinite(spacing) && spacing > columnWidth / 4 ? spacing : columnWidth;
            int column = Math.min(7, (int) (sorted.getFirst().centerX() / columnWidth));
            for (int j = 0; j < sorted.size(); j++) {
                var spot = sorted.get(j);
                if (j > 0) column += Math.max(1, Math.round((spot.centerX() - sorted.get(j - 1).centerX()) / step));
                String rowLabel = i < 26 ? String.valueOf((char) ('A' + i)) : "R" + (i + 1);
                String code = "%s-%02d".formatted(rowLabel, column + 1);
                result.add(new Spot(code, (double) spot.x() / width, (double) spot.y() / height,
                        (double) spot.width() / width, (double) spot.height() / height));
            }
        }
        return List.copyOf(result);
    }
}
