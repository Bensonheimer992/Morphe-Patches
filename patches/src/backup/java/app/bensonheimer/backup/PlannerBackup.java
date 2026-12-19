package app.bensonheimer.backup;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.text.InputType;
import android.util.Base64;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public final class PlannerBackup {
    // Implemented by the patched activity and Realm class, respectively.
    public interface Host {
        Snapshot openPlanner();
        void restorePlanner(String id);
    }
    public interface Snapshot extends Closeable {
        void writeSnapshot(File destination);
    }

    private static final int EXPORT = 0x5310, IMPORT = 0x5311;
    private static final AtomicBoolean busy = new AtomicBoolean();
    private final Activity activity;
    private final Host host;

    private PlannerBackup(Activity activity) {
        this.activity = activity;
        this.host = (Host) activity;
    }

    public static void attach(Activity activity, ViewGroup loginPanel) {
        // Both the signed-in and signed-out panels live in this vertical scroll container.
        ViewGroup parent = (ViewGroup) loginPanel.getParent();
        Button button = new Button(activity);
        button.setText("Local & WebDAV backups");
        button.setAllCaps(false);
        button.setOnClickListener(v -> new PlannerBackup(activity).menu());
        parent.addView(button, 0, new ViewGroup.LayoutParams(-1, -2));
    }

    private void menu() {
        String[] actions = {"Export to file", "Import from file", "Upload to WebDAV", "Restore from WebDAV"};
        new AlertDialog.Builder(activity).setTitle("Planner backups")
                .setItems(actions, (d, index) -> {
                    if (index < 2) pick(index == 0);
                    else webDav(index == 2);
                }).setNegativeButton("Cancel", null).show();
    }

    private void pick(boolean export) {
        Intent intent = new Intent(export ? "android.intent.action.CREATE_DOCUMENT" : "android.intent.action.OPEN_DOCUMENT");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(export ? "application/octet-stream" : "*/*");
        if (export) intent.putExtra(Intent.EXTRA_TITLE, "backup-db.realm");
        try {
            activity.startActivityForResult(intent, export ? EXPORT : IMPORT);
        } catch (android.content.ActivityNotFoundException e) {
            message("No document picker is available.");
        }
    }

    public static void result(Activity activity, int request, int status, Intent data) {
        if ((request != IMPORT && request != EXPORT) || status != Activity.RESULT_OK || data == null) return;
        PlannerBackup ui = new PlannerBackup(activity);
        Uri uri = data.getData();
        if (uri == null || !"content".equals(uri.getScheme())) {
            ui.message("Choose a document using the Android file picker.");
            return;
        }
        if (request == EXPORT) {
            ui.export(file -> {
                try (InputStream in = new FileInputStream(file);
                     OutputStream out = activity.getContentResolver().openOutputStream(uri, "wt")) {
                    BackupFiles.copy(in, out);
                }
            });
        } else {
            ui.restore(file -> {
                try (InputStream in = activity.getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(file)) {
                    BackupFiles.copy(in, out);
                }
            });
        }
    }

    private void webDav(boolean upload) {
        SharedPreferences prefs = activity.getSharedPreferences("planner-webdav", 0);
        ScrollView scroll = new ScrollView(activity);
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        form.setPadding(pad, pad, pad, pad);
        scroll.addView(form);
        EditText url = field(form, "HTTPS URL ending in /backup-db.realm", InputType.TYPE_TEXT_VARIATION_URI);
        EditText user = field(form, "Username", InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText password = field(form, "App password (not saved)", InputType.TYPE_TEXT_VARIATION_PASSWORD);
        url.setText(prefs.getString("url", ""));
        user.setText(prefs.getString("user", ""));
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(upload ? "Upload to WebDAV" : "Restore from WebDAV").setView(scroll)
                .setPositiveButton("Continue", null).setNegativeButton("Cancel", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String address = url.getText().toString().trim();
            String name = user.getText().toString().trim();
            if (name.isEmpty() || name.contains(":")) {
                user.setError("Enter a username without a colon.");
                return;
            }
            if (password.length() == 0) {
                password.setError("Enter an app password.");
                return;
            }
            WebDav dav;
            try {
                byte[] credentials = (name + ":" + password.getText()).getBytes(StandardCharsets.UTF_8);
                dav = new WebDav(address, "Basic " + Base64.encodeToString(credentials, Base64.NO_WRAP));
            } catch (IllegalArgumentException e) {
                url.setError("Enter a direct HTTPS file URL without credentials, query or fragment.");
                return;
            }
            password.setText("");
            dialog.dismiss();
            prefs.edit().putString("url", address).putString("user", name).apply();
            if (upload) {
                run("Checking server…", () -> {
                    String version = dav.currentVersion();
                    return () -> confirm(version == null ? "Create server backup?" : "Replace server backup?",
                            "Upload your full planner to " + address + "? The file is not encrypted at rest by this patch.",
                            "Upload", () -> export(file -> dav.upload(file, version)));
                });
            } else {
                restore(dav::download);
            }
        });
    }

    private EditText field(LinearLayout form, String hint, int type) {
        EditText input = new EditText(activity);
        input.setSingleLine();
        input.setHint(hint);
        input.setInputType(InputType.TYPE_CLASS_TEXT | type);
        input.setSaveEnabled(false);
        form.addView(input);
        return input;
    }

    private interface Transfer { void apply(File file) throws IOException; }
    private interface Task { Runnable perform() throws IOException; }

    private void export(Transfer destination) {
        run("Exporting planner…", () -> {
            File file = new File(activity.getCacheDir(), UUID.randomUUID() + ".realm");
            try {
                // A raw copy of the active database could race a write transaction.
                try (Snapshot planner = host.openPlanner()) {
                    planner.writeSnapshot(file);
                }
                BackupFiles.check(file);
                destination.apply(file);
                return () -> message("Backup exported.");
            } finally {
                file.delete();
            }
        });
    }

    private void restore(Transfer source) {
        confirm("Replace local planner?", "Restore only a trusted School Planner backup. This replaces local data. "
                + "Export any changes you want to keep first.", "Restore", () -> run("Preparing backup…", () -> {
            String id = BackupFiles.newId();
            File directory = new File(activity.getCacheDir(), BackupFiles.directory(id));
            if (!directory.mkdir()) throw new IOException("Cannot create the restore folder.");
            File file = new File(directory, "incoming");
            try {
                source.apply(file);
                BackupFiles.check(file);
            } catch (IOException | RuntimeException e) {
                file.delete();
                directory.delete();
                throw e;
            }
            return () -> {
                try {
                    if (!activity.isFinishing() && !activity.isChangingConfigurations()
                            && activity.getWindow().getDecorView().getWindowToken() != null) {
                        host.restorePlanner(id);
                        return; // WorkManager owns the staged copy and reports the result.
                    }
                    message("Restore cancelled. Keep the backup screen open.");
                } catch (RuntimeException e) {
                    message("Could not start restore.");
                }
                file.delete();
                directory.delete();
            };
        }));
    }

    private void confirm(String title, String detail, String action, Runnable accepted) {
        if (activity.isFinishing() || activity.getWindow().getDecorView().getWindowToken() == null) return;
        new AlertDialog.Builder(activity).setTitle(title).setMessage(detail)
                .setNegativeButton("Cancel", null).setPositiveButton(action, (d, which) -> accepted.run()).show();
    }

    private void run(String progress, Task task) {
        if (!busy.compareAndSet(false, true)) {
            message("A transfer is already in progress.");
            return;
        }
        message(progress);
        new Thread(() -> {
            Runnable done;
            try {
                done = task.perform();
            } catch (IOException e) {
                done = () -> message("Transfer failed. " + e.getMessage());
            } catch (RuntimeException e) {
                done = () -> message("Transfer failed. Check file access and available storage.");
            }
            Runnable completion = done;
            activity.runOnUiThread(() -> {
                busy.set(false);
                completion.run();
            });
        }, "Planner backup").start();
    }

    private void message(String text) {
        Toast.makeText(activity.getApplicationContext(), text, Toast.LENGTH_LONG).show();
    }
}
