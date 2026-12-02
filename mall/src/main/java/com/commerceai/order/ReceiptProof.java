package com.commerceai.order;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import static com.commerceai.order.DigitalShopSettings.bad;

record ReceiptProof(String imageUrl, String hash) {
    private static final String PNG = "data:image/png;base64,";
    private static final String JPEG = "data:image/jpeg;base64,";

    static ReceiptProof read(String image) {
        if (image == null || image.length() > 1_400_000) throw invalid();
        boolean png = image.regionMatches(true, 0, PNG, 0, PNG.length());
        boolean jpeg = image.regionMatches(true, 0, JPEG, 0, JPEG.length());
        if (!png && !jpeg) throw invalid();
        String prefix = png ? PNG : JPEG;
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(image.substring(prefix.length()));
        } catch (IllegalArgumentException error) {
            throw invalid();
        }
        if (bytes.length == 0 || bytes.length > 1_048_576) throw invalid();
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw invalid();
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                if (!reader.getFormatName().equalsIgnoreCase(png ? "png" : "jpeg")
                        || (long) reader.getWidth(0) * reader.getHeight(0) > 4_000_000
                        || reader.read(0) == null) throw invalid();
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException error) {
            throw invalid();
        }
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            return new ReceiptProof(prefix + Base64.getEncoder().encodeToString(bytes), hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static RuntimeException invalid() {
        return bad("请提供有效的 PNG 或 JPEG 收款截图，图片须在 1 MB 以内");
    }
}
