package ru.drivecopilot.mobile;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputFilter;
import android.text.InputType;
import android.util.Base64;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.view.inputmethod.EditorInfo;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Single-device training profile. Operator authentication belongs to the live provider. */
final class DriverAccount {
    private static volatile boolean authenticated;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("driver_account", Context.MODE_PRIVATE);
    }
    static String name(Context context) { return prefs(context).getString("name", ""); }
    static void logout(Context context) { authenticated = false; }

    static byte[] derive(char[] pin, byte[] salt) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(pin,salt,210000,256);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        finally { spec.clearPassword(); }
    }

    private static EditText input(Activity activity, DriverUi ui, String hint, boolean secret) {
        EditText field = new EditText(activity);
        field.setSingleLine(true);
        field.setHint(hint);
        field.setSaveEnabled(false);
        field.setInputType(secret ? InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD :
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(secret ? 8 : 64)});
        ui.styleInput(field);
        field.setId(android.view.View.generateViewId());
        return field;
    }

    private static void addField(DriverUi ui, LinearLayout form, String label, EditText field) {
        TextView title = ui.text(label,14,ui.text,true);
        title.setLabelFor(field.getId());
        ui.add(form,title,12);
        ui.add(form,field,4);
    }

    private static void error(EditText field, String message) {
        field.requestFocus();
        field.setError(message);
        field.announceForAccessibility(message);
    }

    static void authenticate(Activity a, Runnable onSuccess) {
        if (authenticated) { onSuccess.run(); return; }
        SharedPreferences store = prefs(a);
        boolean register = !store.contains("hash");
        String theme = DriverUi.theme(DriverLocale.settings(a));
        boolean dark = !theme.equals("light");
        DriverUi ui = new DriverUi(a, dark, theme.equals("night"));
        ScrollView scroll = new ScrollView(a);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(ui.surface);
        LinearLayout form = ui.column();
        int inset = ui.dp(24);
        form.setPadding(inset,ui.dp(32),inset,ui.dp(24));
        form.setFocusableInTouchMode(true);
        android.widget.FrameLayout page = new android.widget.FrameLayout(a);
        android.widget.FrameLayout.LayoutParams body = new android.widget.FrameLayout.LayoutParams(
                Math.min(a.getResources().getDisplayMetrics().widthPixels,ui.dp(480)), -2,
                android.view.Gravity.CENTER);
        page.addView(form,body);
        page.addOnLayoutChangeListener((view,left,top,right,bottom,prevLeft,prevTop,prevRight,prevBottom) -> {
            int width = Math.min(right-left,ui.dp(480));
            if (width > 0 && body.width != width) { body.width=width; form.setLayoutParams(body); }
        });
        scroll.addView(page);
        a.getWindow().setStatusBarColor(ui.surface);
        a.getWindow().setNavigationBarColor(ui.surface);
        a.getWindow().getDecorView().setSystemUiVisibility(dark ? 0 :
                android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        scroll.setOnApplyWindowInsetsListener(DriverUi::applySafeInsets);
        TextView title = ui.text(ui.msg(register ? R.string.driver_choose_create_profile : R.string.driver_open_profile),
            30, ui.text, true);
        ui.add(form,title,0);
        ui.add(form,ui.text(register ? ui.msg(R.string.driver_profile_privacy)
                : name(a),17,ui.muted,false),8);
        TextView languageChoice=ui.button(ui.msg(R.string.driver_russian)+" / "+ui.msg(R.string.driver_sakha),
            false, () -> ui.language.choose(a, a::recreate));
        ui.add(form,languageChoice,14);
        EditText displayName = input(a,ui,ui.msg(R.string.driver_your_name),false);
        EditText pin = input(a,ui,ui.msg(R.string.driver_pin_digits),true);
        EditText repeat = input(a,ui,ui.msg(R.string.driver_pin_repeat),true);
        if (register) {
            addField(ui,form,ui.msg(R.string.driver_driver_name),displayName);
            ui.addSakhaKeys(form,displayName);
        }
        addField(ui,form,"PIN",pin);
        if (register) addField(ui,form,ui.msg(R.string.driver_pin_repeat_label),repeat);
        displayName.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        pin.setImeOptions(register ? EditorInfo.IME_ACTION_NEXT : EditorInfo.IME_ACTION_DONE);
        repeat.setImeOptions(EditorInfo.IME_ACTION_DONE);
        String submitLabel = ui.msg(register ? R.string.driver_create_profile : R.string.driver_login);
        TextView submit = ui.text(submitLabel,17,ui.accentText,true);
        submit.setGravity(android.view.Gravity.CENTER);
        submit.setMinHeight(ui.dp(54));
        ui.add(form,submit,24);
        a.setContentView(scroll);
        ui.enter(form);
        (register ? repeat : pin).setOnEditorActionListener((field, action, event) ->
            action == EditorInfo.IME_ACTION_DONE && submit.isEnabled() && submit.performClick());
        ui.tappable(submit,ui.accent,13,false,() -> {
            String driver = displayName.getText().toString().trim();
            String code = pin.getText().toString();
            if (register && driver.isEmpty()) { error(displayName,ui.msg(R.string.driver_name_required)); return; }
            if (!code.matches("[0-9]{6,8}")) { error(pin,ui.msg(R.string.driver_pin_required)); return; }
            if (register && !code.contentEquals(repeat.getText())) { error(repeat,ui.msg(R.string.driver_pin_mismatch)); return; }
            long remaining = store.getLong("lockedUntil",0) - System.currentTimeMillis();
            if (remaining > 0) { error(pin,ui.msg(R.string.driver_retry_seconds,(remaining+999)/1000)); return; }
            submit.setEnabled(false);
            languageChoice.setEnabled(false);
            submit.setText(ui.msg(register ? R.string.driver_saving_profile : R.string.driver_validating_pin));
            char[] chars = code.toCharArray();
            worker.execute(() -> {
                boolean valid = false;
                int error = R.string.driver_profile_open_failed;
                try {
                    byte[] salt = register ? new byte[16] : Base64.decode(store.getString("salt",""),Base64.NO_WRAP);
                    if (register) new SecureRandom().nextBytes(salt);
                    byte[] hash = derive(chars,salt);
                    SharedPreferences.Editor edit = store.edit();
                    if (register) {
                        edit.putString("name",driver).putString("salt",Base64.encodeToString(salt,Base64.NO_WRAP))
                            .putString("hash",Base64.encodeToString(hash,Base64.NO_WRAP));
                        valid = true;
                    } else valid = MessageDigest.isEqual(hash,Base64.decode(store.getString("hash",""),Base64.NO_WRAP));
                    if (valid) edit.remove("attempts").remove("lockedUntil");
                    else {
                        int attempts = store.getInt("attempts",0)+1;
                        error = R.string.driver_pin_wrong;
                        if (attempts >= 5) {
                            edit.putLong("lockedUntil",System.currentTimeMillis()+60000);
                            attempts=0;
                            error=R.string.driver_retry_minute;
                        }
                        edit.putInt("attempts",attempts);
                    }
                    if (!edit.commit()) { valid=false; error=R.string.driver_profile_save_failed; }
                } catch (GeneralSecurityException | IllegalArgumentException e) { valid=false; }
                finally { Arrays.fill(chars,'\0'); }
                final boolean accepted = valid;
                final int message = error;
                a.runOnUiThread(() -> {
                    if (a.isDestroyed() || a.isFinishing() || !submit.isAttachedToWindow()) return;
                    submit.setEnabled(true);
                    languageChoice.setEnabled(true);
                    submit.setText(submitLabel);
                    if (!accepted) { error(pin,ui.msg(message)); return; }
                    authenticated=true;
                    android.view.inputmethod.InputMethodManager keyboard = a.getSystemService(android.view.inputmethod.InputMethodManager.class);
                    if (keyboard != null) keyboard.hideSoftInputFromWindow(submit.getWindowToken(),0);
                    onSuccess.run();
                });
            });
        });
    }
}
