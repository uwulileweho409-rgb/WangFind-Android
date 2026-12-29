package com.wangfind.journey.attachment;

import static com.wangfind.journey.attachment.AttachmentPolicy.require;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Process;
import android.os.SystemClock;
import android.provider.DocumentsContract.Document;
import android.view.Gravity;
import android.widget.TextView;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Disposable, permission-free API 31 client. No URI, file name or content is logged or saved. */
@SuppressWarnings("deprecation")
public final class AttachmentActivity extends Activity {
    private static final String PREFIX = "com.wangfind.journey.attachment.";
    private static final String TARGET = "com.wangfind.android";
    private static final int REQUEST = 315;
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final int WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final int PERSIST = Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
    private static final int PREFIX_GRANT = Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;
    private static final int GRANTS = READ | WRITE | PERSIST | PREFIX_GRANT;

    private static final class Armed {
        final boolean pair;
        final String nonce;
        final long start = SystemClock.elapsedRealtime();

        Armed(boolean pair, String nonce) {
            this.pair = pair;
            this.nonce = nonce;
        }

        void check() {
            AttachmentPolicy.session(nonce, SystemClock.elapsedRealtime() - start);
        }
    }

    // Process loss invalidates the one-use share session. Nothing is persisted.
    private static Armed armed;
    private Armed session;
    private TextView label;
    private boolean waiting;
    private boolean sharing;
    private boolean failed;
    private String mode;
    private volatile String phase = "launch";

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        label = new TextView(this);
        label.setGravity(Gravity.CENTER);
        label.setTextSize(16);
        setContentView(label);
        try {
            require(saved == null && Build.VERSION.SDK_INT == 31 &&
                ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE)) &&
                Build.PRODUCT.startsWith("sdk") && Arrays.asList(Build.SUPPORTED_ABIS).contains("x86_64"));
            String[] permissions = getPackageManager().getPackageInfo(
                getPackageName(), PackageManager.GET_PERMISSIONS).requestedPermissions;
            require((permissions == null || permissions.length == 0) && !Environment.isExternalStorageManager());
            require(getPackageManager().getApplicationInfo(TARGET, 0).uid != Process.myUid());
            require(getContentResolver().getPersistedUriPermissions().isEmpty());
            Intent launch = getIntent();
            String action = launch.getAction();
            if (Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action)) {
                phase = "arm";
                sharing = true;
                session = armed;
                armed = null;
                require(session != null && session.pair == Intent.ACTION_SEND_MULTIPLE.equals(action));
                mode = "SHARE";
                receive(launch);
                return;
            }
            require(launch.getClipData() == null && launch.getData() == null &&
                !launch.hasExtra(Intent.EXTRA_STREAM) && (launch.getFlags() & GRANTS) == 0);
            require(action != null && action.startsWith(PREFIX));
            mode = action.substring(PREFIX.length());
            require(Arrays.asList("PICK", "PAIR", "CANCEL", "OPEN", "ARM_SINGLE", "ARM_PAIR").contains(mode));
            boolean pair = mode.equals("PAIR") || mode.equals("CANCEL") || mode.equals("ARM_PAIR");
            session = new Armed(pair, launch.getStringExtra("nonce"));
            session.check();
            if (mode.startsWith("ARM_")) {
                armed = session;
                enableShare(true);
                done("WF15_" + mode + "_READY");
                return;
            }
            armed = null;
            enableShare(false);
            Intent request = new Intent(mode.equals("OPEN") ? Intent.ACTION_OPEN_DOCUMENT : Intent.ACTION_GET_CONTENT)
                .addCategory(Intent.CATEGORY_OPENABLE);
            if (mode.equals("OPEN")) {
                request.setType(AttachmentPolicy.TEXT); // Let Android launch its own DocumentsUI.
            } else {
                request.setPackage(TARGET).setType(pair ? "*/*" : "text/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, pair ?
                        new String[]{AttachmentPolicy.TEXT, AttachmentPolicy.PDF} : new String[]{AttachmentPolicy.TEXT});
                if (pair) request.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            waiting = true;
            label.setText("WF15_WAITING");
            startActivityForResult(request, REQUEST);
        } catch (Exception ignored) {
            reject();
        }
    }

    @Override protected void onNewIntent(Intent input) {
        super.onNewIntent(input);
        reject(); // A new test must not inherit a running task or its grants.
    }

    @Override protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        try {
            phase = "result";
            require(waiting && request == REQUEST && !failed);
            waiting = false;
            session.check();
            if (mode.equals("CANCEL")) {
                require(code == RESULT_CANCELED && data == null);
                require(getContentResolver().getPersistedUriPermissions().isEmpty());
                done("WF15_CANCEL_OK_0");
                return;
            }
            require(code == RESULT_OK && data != null && !data.hasExtra(Intent.EXTRA_STREAM));
            receive(data);
        } catch (Exception ignored) {
            reject();
        }
    }

    private boolean granted(Uri uri, int flag) {
        return checkUriPermission(uri, Process.myPid(), Process.myUid(), flag) == PackageManager.PERMISSION_GRANTED;
    }

    private void receive(Intent input) {
        session.check();
        phase = "envelope";
        int count = session.pair ? 2 : 1;
        boolean system = mode.equals("OPEN");
        int flags = input.getFlags() & GRANTS;
        require((flags & READ) != 0 && (flags & PREFIX_GRANT) == 0 && (system || flags == READ));
        require(input.getSelector() == null && !input.hasExtra(Intent.EXTRA_TEXT) && !input.hasExtra(Intent.EXTRA_HTML_TEXT));
        ClipData clip = input.getClipData();
        require(clip == null ? !sharing && count == 1 : clip.getItemCount() == count);
        if (!system) {
            String[] types = null;
            if (clip != null) {
                int n = clip.getDescription().getMimeTypeCount();
                require(n == count);
                types = new String[n];
                for (int i = 0; i < n; i++) types[i] = clip.getDescription().getMimeType(i);
            }
            AttachmentPolicy.types(session.pair, input.getType(), types);
        }
        if (sharing || count > 1) require(input.getData() == null);
        ArrayList<Uri> streams = null;
        if (sharing && count > 1) {
            streams = input.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            require(streams != null && streams.size() == count);
        }
        Uri[] files = new Uri[count];
        for (int i = 0; i < count; i++) {
            ClipData.Item item = clip == null ? null : clip.getItemAt(i);
            if (item != null) {
                require(item.getHtmlText() == null && item.getText() == null && item.getIntent() == null);
            }
            Uri file = item == null ? input.getData() : item.getUri();
            require(file != null);
            AttachmentPolicy.document(file.toString());
            if (sharing) {
                require(file.equals(streams == null ? input.getParcelableExtra(Intent.EXTRA_STREAM) : streams.get(i)));
            } else if (count == 1) require(file.equals(input.getData()));
            require(granted(file, READ) && (system || !granted(file, WRITE)));
            files[i] = file;
        }
        require(count == 1 || !files[0].equals(files[1]));
        label.setText("WF15_CHECKING");
        new Thread(() -> {
            try {
                verify(files, system);
                // OPEN_DOCUMENT flags belong to the system picker. Never request or exercise write/persistence.
                String result = system ? "WF15_OPEN_READ_1\nflagW=" + bit((flags & WRITE) != 0) +
                    " grantW=" + bit(granted(files[0], WRITE)) + " persistable=" + bit((flags & PERSIST) != 0)
                    : "WF15_" + mode + "_OK_" + count;
                runOnUiThread(() -> done(result));
            } catch (Exception ignored) {
                runOnUiThread(this::reject);
            }
        }, "SyntheticAttachment").start();
    }

    private void verify(Uri[] files, boolean system) throws Exception {
        phase = "metadata";
        Set<String> remaining = new HashSet<>();
        remaining.add(AttachmentPolicy.TEXT);
        if (session.pair) remaining.add(AttachmentPolicy.PDF);
        String[] columns = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS};
        byte[][] expected = new byte[files.length][];
        for (int i = 0; i < files.length; i++) {
            try (Cursor c = getContentResolver().query(files[i], columns, null, null, null)) {
                require(c != null && c.getCount() == 1 && c.moveToFirst());
                require(files[i].getLastPathSegment().equals(c.getString(0)) && !c.isNull(2) && !c.isNull(4));
                require(remaining.remove(c.getString(3)));
                expected[i] = AttachmentPolicy.sample(session.nonce, c.getString(1), c.getString(3), c.getLong(2), c.getInt(4));
            }
        }
        require(remaining.isEmpty());
        phase = "bytes";
        for (int i = 0; i < files.length; i++) {
            session.check();
            require(granted(files[i], READ) && (system || !granted(files[i], WRITE)));
            try (InputStream stream = getContentResolver().openInputStream(files[i])) {
                AttachmentPolicy.bytes(stream, expected[i]);
            }
        }
        require(getContentResolver().getPersistedUriPermissions().isEmpty());
        session.check();
    }

    private static int bit(boolean value) {
        return value ? 1 : 0;
    }

    private void enableShare(boolean enabled) {
        getPackageManager().setComponentEnabledSetting(new ComponentName(this, PREFIX + "SyntheticShare"),
            enabled ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP);
    }

    private void done(String result) {
        if (failed || isFinishing() || isDestroyed()) return;
        label.setText(result);
        label.setOnClickListener(v -> {
            finishAndRemoveTask();
            if (sharing) enableShare(false);
        });
    }

    @Override protected void onDestroy() {
        if (sharing) enableShare(false);
        super.onDestroy();
    }

    private void reject() {
        failed = true;
        armed = null;
        label.setText("WF15_REJECTED_" + phase);
        label.setOnClickListener(v -> finishAndRemoveTask());
        enableShare(false);
    }
}
