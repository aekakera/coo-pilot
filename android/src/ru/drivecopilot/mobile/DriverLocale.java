package ru.drivecopilot.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.LocaleList;
import android.widget.EditText;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** App language is independent of the phone language, including before sign-in. */
final class DriverLocale {
    static final String RUSSIAN = "ru";
    static final String SAKHA = "sah";
    static final String PREFERENCES = "driver-work";
    private static final String LANGUAGE = "language";
    private static final Pattern SAKHA_LETTERS = Pattern.compile("[ҔҕҤҥӨөҺһҮү]");

    final String code;
    final Locale locale;
    private final Context resources;

    DriverLocale(Context context) {
        String selection = settings(context).getString(LANGUAGE, RUSSIAN);
        code = SAKHA.equals(selection) ? SAKHA : RUSSIAN;
        locale = Locale.forLanguageTag(code + "-RU");
        Configuration config = new Configuration(context.getResources().getConfiguration());
        config.setLocales(new LocaleList(locale));
        resources = context.createConfigurationContext(config);
    }

    static SharedPreferences settings(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }

    boolean isSakha() { return SAKHA.equals(code); }

    String get(int id, Object... args) {
        return args.length == 0 ? resources.getString(id) : resources.getString(id, args);
    }

    void choose(Activity activity, Runnable changed) {
        String[] languages = {get(R.string.driver_russian), get(R.string.driver_sakha)};
        new AlertDialog.Builder(activity).setTitle(get(R.string.driver_language))
            .setSingleChoiceItems(languages, isSakha() ? 1 : 0, (dialog, index) -> {
                dialog.dismiss();
                String choice = index == 1 ? SAKHA : RUSSIAN;
                if (!choice.equals(code)) {
                    settings(activity).edit().putString(LANGUAGE, choice).apply();
                    changed.run();
                }
            }).setNegativeButton(get(R.string.driver_close), null).show();
    }

    void configure(EditText input) {
        input.setTextLocale(locale);
        input.setImeHintLocales(new LocaleList(locale));
    }

    String requestLanguage(String text) {
        return isSakha() || containsSakhaLetters(text) ? SAKHA : RUSSIAN;
    }

    static boolean containsSakhaLetters(String text) {
        return SAKHA_LETTERS.matcher(Normalizer.normalize(text, Normalizer.Form.NFC)).find();
    }

    static String searchKey(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    String payment(String value) {
        switch (value) {
            case "Наличные": return get(R.string.driver_cash);
            case "Картой": return get(R.string.driver_card);
            case "Перевод": return get(R.string.driver_transfer);
            default: return value;
        }
    }

    String orderConditions(String value) {
        switch (value) {
            case "Встреча у главного входа": return get(R.string.driver_conditions_entrance);
            case "Без дополнительных условий": return get(R.string.driver_conditions_none);
            default: return value;
        }
    }

    String simulatorReply(String value) {
        switch (value) {
            case "У главного входа.": return get(R.string.driver_chat_entrance);
            case "Спасибо, выхожу.": return get(R.string.driver_chat_thanks);
            case "Сообщение получил.": return get(R.string.driver_chat_received);
            default: return value;
        }
    }
}
