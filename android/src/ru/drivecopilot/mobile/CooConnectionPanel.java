package ru.drivecopilot.mobile;

import android.content.Context;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

final class CooConnectionPanel extends LinearLayout {
    enum State { CHECKING, READY, FAILED }

    private final DriverUi ui;
    private final TextView title, detail, origin, dot, check, access, save, reset, validation;
    private final EditText address;
    private final ProgressBar progress;
    private String saved;

    CooConnectionPanel(Context context, DriverUi ui, String saved, String effectiveOrigin,
                       Consumer<CooConnectionPanel> checkConnection, BiConsumer<CooConnectionPanel,String> saveOrigin,
                       Consumer<CooConnectionPanel> enterCode, Runnable exportJournal) {
        super(context);
        this.ui=ui;
        this.saved=saved;
        setOrientation(VERTICAL);

        LinearLayout connection=ui.card(ui.surface);
        LinearLayout status=ui.row();
        dot=ui.text("●",13,ui.muted,true);
        dot.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        status.addView(dot,new LayoutParams(ui.dp(24),-2));
        title=ui.text("",19,ui.text,true);
        title.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        status.addView(title,new LayoutParams(0,-2,1));
        progress=new ProgressBar(context,null,android.R.attr.progressBarStyleSmall);
        progress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(ui.accentInk));
        progress.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LayoutParams spinner=new LayoutParams(ui.dp(20),ui.dp(20));
        spinner.setMarginStart(ui.dp(12));
        status.addView(progress,spinner);
        connection.addView(status);
        detail=ui.text("",14,ui.muted,false);
        ui.add(connection,detail,8);
        origin=ui.text(effectiveOrigin,13,ui.muted,false);
        origin.setTextDirection(View.TEXT_DIRECTION_LTR);
        origin.setTextIsSelectable(true);
        ui.add(connection,origin,12);
        boolean local=effectiveOrigin.startsWith("http://");
        if(local)ui.add(connection,ui.text(ui.msg(R.string.driver_ai_local_server),13,ui.muted,false),6);
        check=ui.button(ui.msg(R.string.driver_ai_status_check),false,()->checkConnection.accept(this));
        ui.add(connection,check,16);
        access=ui.button(ui.msg(R.string.driver_ai_enter_code),true,()->enterCode.accept(this));
        access.setVisibility(GONE);
        ui.add(connection,access,8);
        addView(connection);

        LinearLayout form=ui.card(ui.surface);
        form.addView(ui.text(ui.msg(R.string.driver_ai_server),17,ui.text,true));
        address=new EditText(context);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setSingleLine(true);
        address.setTextDirection(View.TEXT_DIRECTION_LTR);
        address.setFilters(new InputFilter[]{new InputFilter.LengthFilter(255)});
        address.setHint(R.string.driver_ai_server_placeholder);
        address.setContentDescription(ui.msg(R.string.driver_ai_server));
        address.setText(saved);
        ui.styleInput(address);
        ui.add(form,address,10);
        validation=ui.text(ui.msg(R.string.driver_ai_server_invalid),13,ui.danger,false);
        validation.setVisibility(GONE);
        validation.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(form,validation,6);
        save=ui.button(ui.msg(R.string.driver_ai_save_check),true,()->{
            String value=CooEndpoint.normalizeOrigin(address.getText().toString());
            if(value==null)validation.setVisibility(VISIBLE);
            else saveOrigin.accept(this,value);
        });
        ui.add(form,save,12);
        reset=ui.button(ui.msg(R.string.driver_ai_reset_server),false,()->saveOrigin.accept(this,""));
        ui.add(form,reset,8);
        form.setVisibility(local?GONE:VISIBLE);
        ui.add(this,form,12);
        ui.add(this,ui.actionRow(ui.msg(R.string.driver_download_ai_logs),null,"history",exportJournal),12);

        address.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value,int start,int count,int after) {}
            @Override public void onTextChanged(CharSequence value,int start,int before,int count) { updateActions(); }
            @Override public void afterTextChanged(Editable value) { validation.setVisibility(GONE); }
        });
        updateActions();
    }

    void show(State state,String headline,String explanation) {
        title.setText(headline);
        detail.setText(explanation);
        detail.setVisibility(explanation.isEmpty()?GONE:VISIBLE);
        boolean checking=state==State.CHECKING;
        dot.setTextColor(state==State.READY?ui.accentInk:state==State.FAILED?ui.danger:ui.muted);
        progress.setVisibility(checking?VISIBLE:GONE);
        access.setVisibility(GONE);
        check.setEnabled(!checking);
        check.setAlpha(checking?.55f:1f);
    }

    void offerCode() { access.setVisibility(VISIBLE); }

    void serverSaved(String value,String effectiveOrigin) {
        saved=value;
        address.setText(value);
        address.clearFocus();
        origin.setText(effectiveOrigin);
        updateActions();
    }

    private void updateActions() {
        String input=address.getText().toString().trim();
        String normalized=CooEndpoint.normalizeOrigin(input);
        boolean changed=!saved.equals(normalized);
        save.setEnabled(changed);
        save.setBackgroundTintList(android.content.res.ColorStateList.valueOf(changed?ui.accent:ui.raised));
        save.setTextColor(changed?ui.accentText:ui.muted);
        reset.setVisibility(saved.isEmpty()?GONE:VISIBLE);
    }
}
