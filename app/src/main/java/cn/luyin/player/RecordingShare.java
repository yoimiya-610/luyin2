package cn.luyin.player;

import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Prepares read-only attachments for the Android sharesheet. */
public final class RecordingShare {
    public static final class Provider extends FileProvider {}

    private RecordingShare() {}

    static Intent prepare(Context context, List<Recording> rows) throws IOException {
        if (rows.isEmpty()) throw new IllegalArgumentException("No recordings to share");
        File root = new File(context.getCacheDir(), "shared_recordings");
        Files.createDirectories(root.toPath());
        pruneExpired(root, System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1));

        RecordingExporter exporter = new RecordingExporter(context);
        boolean single = rows.size() == 1;
        String mime = single ? exporter.mime(rows.get(0)) : "application/zip";
        String name = single ? exporter.name(rows.get(0), mime) : "录音随听-"
                + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()) + ".zip";
        File directory = Files.createTempDirectory(root.toPath(), "share-").toFile();
        File attachment = new File(directory, name);
        boolean ready = false;
        try {
            Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".share", attachment);
            exporter.export(rows, uri);
            // Keep finished attachments available while the receiving app reads them.
            directory.setLastModified(System.currentTimeMillis());
            Intent send = new Intent(Intent.ACTION_SEND).setType(mime)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(new ClipData(name, new String[]{mime}, new ClipData.Item(uri)));
            Intent chooser = Intent.createChooser(send, null)
                    .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                            new ComponentName[]{new ComponentName(context.getPackageName(), "cn.luyin.player.MainActivity")});
            ready = true;
            return chooser;
        } finally {
            if (!ready) {
                attachment.delete();
                directory.delete();
            }
        }
    }

    private static void pruneExpired(File root, long cutoff) {
        File[] directories = root.listFiles();
        if (directories == null) return;
        for (File directory : directories) {
            if (!directory.getName().startsWith("share-") || directory.lastModified() >= cutoff) continue;
            File[] attachments = directory.listFiles();
            if (attachments == null) continue;
            for (File attachment : attachments) attachment.delete();
            directory.delete();
        }
    }
}
