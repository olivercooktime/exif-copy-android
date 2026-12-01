package com.exifcopy.mobile;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

final class JpegExport {
    private JpegExport() {}

    static byte[] encode(byte[] bytes, ExifCodec.Image input) throws IOException {
        if (input.animated()) throw new IOException("此图是动图。请选择「保持原格式」以保留全部帧。");
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB);
        Bitmap image = null;
        Bitmap flattened = null;
        try {
            image = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
            if (image == null || image.getWidth() != input.width() || image.getHeight() != input.height()) {
                throw new IOException("无法按原尺寸转换为 JPG。可改用「保持原格式」。");
            }
            Bitmap output = image;
            if (image.hasAlpha()) {
                flattened = Bitmap.createBitmap(image.getWidth(), image.getHeight(), Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(flattened);
                canvas.drawColor(Color.WHITE);
                canvas.drawBitmap(image, 0f, 0f, null);
                flattened.setHasAlpha(false);
                output = flattened;
            }
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            if (!output.compress(Bitmap.CompressFormat.JPEG, 100, encoded)) {
                throw new IOException("无法编码 JPG。可改用「保持原格式」。");
            }
            return encoded.toByteArray();
        } catch (OutOfMemoryError e) {
            throw new IOException("图片太大，当前内存不足以转换 JPG。请选择「保持原格式」。", e);
        } finally {
            if (flattened != null) flattened.recycle();
            if (image != null) image.recycle();
        }
    }
}
