package io.github.yangyh02.aja;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Copy the original PNG to an app-created photo or a user-selected document. */
final class SponsorImage {
    static final String ASSET = "sponsor_qrcode.png";
    static final String NAME = "AJA-赞助码.png";

    static void write(Context context, Uri document) throws IOException {
        if (document != null) {
            copy(context, document);
            return;
        }
        if (Build.VERSION.SDK_INT < 29) throw new IOException("Document required");
        ContentResolver resolver = context.getContentResolver();
        ContentValues image = new ContentValues();
        image.put(MediaStore.Images.Media.DISPLAY_NAME, NAME);
        image.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        image.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/AJA");
        image.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri photo = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, image);
        if (photo == null) throw new IOException("Could not create photo");
        try {
            copy(context, photo);
            image.clear();
            image.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (resolver.update(photo, image, null, null) != 1) throw new IOException("Photo not published");
        } catch (IOException | RuntimeException failure) {
            try { resolver.delete(photo, null, null); }
            catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static void copy(Context context, Uri to) throws IOException {
        try (InputStream input = context.getAssets().open(ASSET);
             OutputStream output = context.getContentResolver().openOutputStream(to, "w")) {
            if (output == null) throw new IOException("No destination stream");
            byte[] buffer = new byte[8192];
            int n;
            while ((n = input.read(buffer)) != -1) output.write(buffer, 0, n);
        }
    }
}
