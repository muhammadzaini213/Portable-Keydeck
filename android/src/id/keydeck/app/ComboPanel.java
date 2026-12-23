package id.keydeck.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** The DECK page: a toolbar with the profile menu over the grid of buttons. */
final class ComboPanel implements ComboGridView.Listener, View.OnClickListener {
    interface Host extends KeyboardPanel.Host {
        /** Ask the PC to start one of its actions. */
        void runAction(String id);
    }

    static final int REQUEST_EXPORT = 1101;
    static final int REQUEST_IMPORT = 1102;
    private static final int MAX_FILE_BYTES = 256 * 1024;

    private interface NameResult {
        void onName(String name);
    }

    private final Activity activity;
    private final Host host;
    private final LinearLayout box;
    private final ComboGridView grid;
    private final Button profileButton;
    private final TextView hint;
    private final Button layoutButton;
    private final Button resetButton;
    private final Button doneButton;
    private final ComboProfile.Book book;
    private PcActions actions = PcActions.NONE;
    /** The last short message, replaced by the next one. */
    private Toast shortToast;

    ComboPanel(Activity activity, Host host) {
        this.activity = activity;
        this.host = host;
        book = ComboProfile.Book.load(activity);

        box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(6), 0, 0);

        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        // Takes the free space; in layout mode the hint has it instead.
        FrameLayout left = new FrameLayout(activity);
        profileButton = Ui.button(activity, "", Ui.COLOR_ACCENT, Ui.COLOR_PANEL_2, Ui.COLOR_BORDER, this);
        profileButton.setSingleLine(true);
        profileButton.setEllipsize(android.text.TextUtils.TruncateAt.END);
        FrameLayout.LayoutParams profileLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        profileLp.leftMargin = dp(2);
        left.addView(profileButton, profileLp);
        hint = new TextView(activity);
        hint.setText(R.string.combo_hint_layout);
        hint.setTextColor(Ui.COLOR_MUTED);
        hint.setTextSize(11);
        hint.setMaxLines(2);
        hint.setPadding(dp(4), 0, dp(4), 0);
        left.addView(hint);
        bar.addView(left, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        layoutButton = barButton(bar, R.string.btn_layout, Ui.COLOR_TEXT);
        resetButton = barButton(bar, R.string.btn_reset, Ui.COLOR_BAD);
        doneButton = barButton(bar, R.string.btn_done, Ui.COLOR_OK);
        box.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)));

        // Together as tall as the keyboard, so the area above keeps its size.
        grid = new ComboGridView(activity, book.current().slots, this);
        box.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(238)));
        showProfileName();
        setEditing(false);
    }

    private Button barButton(LinearLayout bar, int label, int color) {
        Button button = Ui.button(activity, activity.getString(label), color,
                Ui.COLOR_PANEL_2, Ui.COLOR_BORDER, this);
        Ui.addCompact(bar, button);
        return button;
    }

    private int dp(float value) {
        return Ui.dp(activity, value);
    }

    private void toast(String text) {
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }

    View view() {
        return box;
    }

    void setEditing(boolean editing) {
        grid.setEditing(editing);
        profileButton.setVisibility(editing ? View.GONE : View.VISIBLE);
        hint.setVisibility(editing ? View.VISIBLE : View.GONE);
        layoutButton.setVisibility(editing ? View.GONE : View.VISIBLE);
        resetButton.setVisibility(editing ? View.VISIBLE : View.GONE);
        doneButton.setVisibility(editing ? View.VISIBLE : View.GONE);
    }

    boolean isEditing() {
        return grid.isEditing();
    }

    void releaseAll() {
        grid.releaseAll();
    }

    @Override
    public void onClick(View view) {
        host.onKeyTap();
        if (view == layoutButton) {
            setEditing(true);
        } else if (view == doneButton) {
            setEditing(false);
        } else if (view == resetButton) {
            confirm(activity.getString(book.current().startsEmpty()
                    ? R.string.combo_clear_confirm : R.string.combo_reset_confirm), R.string.btn_reset, () -> {
                book.current().reset(activity);
                showProfile();
            });
        } else if (view == profileButton) {
            grid.releaseAll();
            pickProfile();
        }
    }

    private void confirm(String message, int action, Runnable run) {
        new AlertDialog.Builder(activity)
                .setMessage(message)
                .setNegativeButton(R.string.combo_cancel, null)
                .setPositiveButton(action, (dialog, which) -> run.run())
                .show();
    }

    // ------------------------------------------------------------------
    // Profiles
    // ------------------------------------------------------------------
    private void showProfileName() {
        profileButton.setText(book.current().name + "  ▾");
    }

    /** Save, then show the active profile. */
    private void showProfile() {
        book.save(activity);
        grid.setSlots(book.current().slots);
        showProfileName();
    }

    private void addProfile(ComboProfile profile) {
        book.profiles.add(profile);
        book.active = book.profiles.size() - 1;
        showProfile();
    }

    private void pickProfile() {
        String[] names = new String[book.profiles.size()];
        for (int i = 0; i < names.length; i++) names[i] = book.profiles.get(i).name;
        new AlertDialog.Builder(activity)
                .setTitle(R.string.profile_title)
                .setSingleChoiceItems(names, book.active, (dialog, which) -> {
                    host.onKeyTap();
                    book.active = which;
                    showProfile();
                    dialog.dismiss();
                })
                .setNeutralButton(R.string.profile_manage, (dialog, which) -> manageProfiles())
                .setNegativeButton(R.string.combo_cancel, null)
                .show();
    }

    private void manageProfiles() {
        final ComboProfile current = book.current();
        String[] actions = {
                activity.getString(R.string.profile_new),
                activity.getString(R.string.profile_import),
                activity.getString(R.string.profile_export, current.name),
                activity.getString(R.string.profile_rename, current.name),
                activity.getString(R.string.profile_delete, current.name),
        };
        new AlertDialog.Builder(activity)
                .setTitle(R.string.profile_manage)
                .setItems(actions, (dialog, which) -> {
                    host.onKeyTap();
                    if (which == 0) {
                        newProfile();
                    } else if (which == 1) {
                        if (hasRoom()) openFile(Intent.ACTION_OPEN_DOCUMENT, "*/*", null, REQUEST_IMPORT);
                    } else if (which == 2) {
                        // A plain name: some file pickers refuse special characters.
                        String file = current.name.replaceAll("[^\\p{L}\\p{N} _-]", "_").trim();
                        openFile(Intent.ACTION_CREATE_DOCUMENT, "application/json",
                                "KeyDeck " + file + ".json", REQUEST_EXPORT);
                    } else if (which == 3) {
                        askName(current.name, name -> {
                            current.name = name;
                            showProfile();
                        });
                    } else if (book.profiles.size() == 1) {
                        toast(activity.getString(R.string.profile_last));
                    } else {
                        confirm(activity.getString(R.string.profile_delete_confirm, current.name),
                                R.string.combo_delete, () -> {
                                    book.profiles.remove(current);
                                    book.active = 0;
                                    showProfile();
                                });
                    }
                })
                .show();
    }

    private boolean hasRoom() {
        if (book.profiles.size() < ComboProfile.MAX_PROFILES) return true;
        toast(activity.getString(R.string.profile_full, ComboProfile.MAX_PROFILES));
        return false;
    }

    private void newProfile() {
        if (!hasRoom()) return;
        String[] names = new String[ComboProfile.TEMPLATES.length];
        for (int i = 0; i < names.length; i++) {
            names[i] = ComboProfile.templateName(activity, ComboProfile.TEMPLATES[i]);
        }
        new AlertDialog.Builder(activity)
                .setTitle(R.string.profile_new)
                .setItems(names, (dialog, which) -> {
                    host.onKeyTap();
                    final String template = ComboProfile.TEMPLATES[which];
                    final ComboProfile profile = ComboProfile.fromTemplate(activity, template);
                    if (profile.startsEmpty()) {
                        askName("", name -> {
                            profile.name = name;
                            addProfile(profile);
                        });
                        return;
                    }
                    addProfile(profile);
                    if ("obs".equals(template)) {
                        new AlertDialog.Builder(activity).setMessage(R.string.profile_obs_note)
                                .setPositiveButton(R.string.macro_ok, null).show();
                    }
                })
                .show();
    }

    private void askName(String old, final NameResult result) {
        final EditText input = new EditText(activity);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(Combo.MAX_NAME)});
        input.setText(old);
        input.setSelection(input.length());
        FrameLayout frame = new FrameLayout(activity);
        frame.setPadding(dp(20), dp(8), dp(20), 0);
        frame.addView(input);
        new AlertDialog.Builder(activity)
                .setTitle(R.string.profile_name)
                .setView(frame)
                .setNegativeButton(R.string.combo_cancel, null)
                .setPositiveButton(R.string.combo_save, (dialog, which) -> {
                    String name = ComboProfile.cleanName(input.getText().toString());
                    if (!name.isEmpty()) result.onName(name);
                })
                .show();
    }

    // ------------------------------------------------------------------
    // Files, through the system file picker (no storage permission)
    // ------------------------------------------------------------------
    private void openFile(String action, String type, String title, int request) {
        Intent intent = new Intent(action).addCategory(Intent.CATEGORY_OPENABLE).setType(type);
        if (title != null) intent.putExtra(Intent.EXTRA_TITLE, title);
        try {
            activity.startActivityForResult(intent, request);
        } catch (ActivityNotFoundException exc) {
            toast(activity.getString(R.string.profile_no_picker));
        }
    }

    void onFilePicked(int request, Uri uri) {
        if (request == REQUEST_EXPORT) exportTo(uri);
        else importFrom(uri);
    }

    private void exportTo(Uri uri) {
        // "wt" cuts an older, longer file.
        try (OutputStream out = activity.getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) throw new IOException("no stream");
            out.write(book.current().toFile().getBytes(StandardCharsets.UTF_8));
            toast(activity.getString(R.string.profile_exported, book.current().name));
        } catch (IOException | JSONException | RuntimeException exc) {
            toast(activity.getString(R.string.profile_export_failed));
        }
    }

    private void importFrom(Uri uri) {
        final ComboProfile profile;
        try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("no stream");
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) > 0) {
                data.write(buffer, 0, count);
                if (data.size() > MAX_FILE_BYTES) throw new IOException("too large");
            }
            profile = ComboProfile.fromFile(new String(data.toByteArray(), StandardCharsets.UTF_8));
        } catch (IOException | JSONException | RuntimeException | StackOverflowError exc) {
            // StackOverflowError: JSON nested thousands of levels deep.
            toast(activity.getString(R.string.profile_import_failed));
            return;
        }
        // A macro can type anything on the PC, so the user decides.
        confirm(activity.getString(R.string.profile_import_confirm, profile.name,
                profile.count(false), profile.count(true)), R.string.profile_import_yes, () -> {
            if (hasRoom()) addProfile(profile);
        });
    }

    // ------------------------------------------------------------------
    // Grid
    // ------------------------------------------------------------------
    @Override
    public void sendKey(int code, boolean down) {
        host.sendKey(code, down);
    }

    @Override
    public void onKeyTap() {
        host.onKeyTap();
    }

    @Override
    public void onEditCombo(final int slot) {
        grid.releaseAll();
        final Combo[] slots = book.current().slots;
        ComboEditor.show(activity, slots[slot], actions, host::onKeyTap, combo -> {
            slots[slot] = combo;
            book.save(activity);
            grid.invalidate();
        });
    }

    @Override
    public void onEmptyTap() {
        shortToast(R.string.combo_empty);
    }

    private void shortToast(int text) {
        if (shortToast != null) shortToast.cancel();
        shortToast = Toast.makeText(activity, text, Toast.LENGTH_SHORT);
        shortToast.show();
    }

    // ------------------------------------------------------------------
    // Actions on the PC
    // ------------------------------------------------------------------
    /** What the connected receiver offers; NONE while there is none. */
    void setActions(PcActions actions) {
        this.actions = actions;
    }

    @Override
    public void onRunAction(String id) {
        if (actions.names.containsKey(id)) host.runAction(id);
        else shortToast(R.string.action_unavailable);
    }

    /** The receiver's answer to an action, null error = started. */
    void onActionResult(String error) {
        // "repeated" is a double tap: the first one started it.
        if (error == null || "repeated".equals(error)) return;
        shortToast("failed".equals(error) ? R.string.action_failed : R.string.action_unavailable);
    }

    @Override
    public void onCombosMoved() {
        book.save(activity);
    }
}
