package tv.fred.smart;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.function.IntConsumer;
import static tv.fred.smart.Feeds.*;

final class Options {
    private final MainActivity host;
    private final SharedPreferences prefs;
    private final Sources sources;
    private final ComponentName home;

    Options(MainActivity host) {
        this.host=host;
        prefs=host.prefs;
        sources=host.sources;
        home=new ComponentName(host,host.getPackageName()+".Home");
    }

    void pick(String title, String[] choices, IntConsumer onSelect) {
        new AlertDialog.Builder(host).setTitle(title).setItems(choices,(d,i) -> onSelect.accept(i))
            .setNegativeButton("Cancel",null).show();
    }

    void settings() {
        boolean auto=prefs.getBoolean("auto",true);
        boolean launcher=host.getPackageManager().getComponentEnabledSetting(home)==PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        List<String> names=new ArrayList<>(Arrays.asList("Add source","Auto quality   ·   "+(auto?"On":"Off"),
            "Start screen   ·   "+prefs.getString("start","Sports"),"Hidden channels","Clear history",
            launcher ? "Disable Home app option" : "Start with TV   ·   Home app option","Android settings",
            "Keyboard   ·   " + (german() ? "Deutsch (QWERTZ)" : "Android")));
        int firstSource = names.size();
        for (Source s : sources.sources.values()) names.add(s.label()+"   ·   "+(sources.enabled(s)?"Enabled":"Disabled"));
        pick("Settings",names.toArray(new String[0]),i -> {
            switch(i) {
                case 0 -> add();
                case 1 -> { prefs.edit().putBoolean("auto",!auto).apply(); host.render(); }
                case 2 -> pick("Start screen",Arrays.copyOf(MainActivity.TABS,4),n -> {
                    prefs.edit().putString("start",MainActivity.TABS[n]).apply();
                    host.message("Start screen saved");
                });
                case 3 -> host.navigate("Hidden","");
                case 4 -> confirm("Clear viewing history?", "Favorites will be kept.",() -> {
                    host.history.clear(); host.saveHistory(); host.render();
                });
                case 5 -> confirm(launcher ? "Disable Home app option?" : "Offer Fred TV as a Home app?",
                    launcher ? "Choose your original launcher in Android settings." :
                    "Only on boxes that support changing Home. Choosing Fred TV as the default replaces the Home screen until you switch back. Android settings are also available here.",
                    () -> {
                        host.getPackageManager().setComponentEnabledSetting(home,launcher ?
                            PackageManager.COMPONENT_ENABLED_STATE_DISABLED : PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                            PackageManager.DONT_KILL_APP);
                        openSettings(Settings.ACTION_HOME_SETTINGS);
                    });
                case 6 -> openSettings(Settings.ACTION_SETTINGS);
                case 7 -> pick("Keyboard",new String[]{"Deutsch (QWERTZ)","Android keyboard","Android keyboard settings"},n -> {
                    if (n==2) { openSettings(Settings.ACTION_INPUT_METHOD_SETTINGS); return; }
                    prefs.edit().putBoolean("germanKeyboard",n==0).apply();
                    host.message(n==0 ? "Deutsch (QWERTZ)" : "Android keyboard");
                });
                default -> manage(new ArrayList<>(sources.sources.values()).get(i-firstSource));
            }
        });
    }

    private void openSettings(String action) {
        try { host.startActivity(new Intent(action)); }
        catch (ActivityNotFoundException e) { host.message("This box does not offer that settings screen."); }
    }

    private void confirm(String title, String message, Runnable action) {
        new AlertDialog.Builder(host).setTitle(title).setMessage(message).setNegativeButton("Cancel",null)
            .setPositiveButton("Continue",(d,i) -> action.run()).show();
    }

    private void manage(Source s) {
        pick(s.label(),new String[]{"Edit","Refresh",sources.enabled(s)?"Disable":"Enable","Remove"},i -> {
            if (i==0) form(s.xtream(),s);
            if (i==1) sources.refresh(s,true);
            if (i==2) sources.toggle(s);
            if (i==3) confirm("Remove "+s.label()+"?","The saved source and login will be removed.",() -> sources.remove(s));
        });
    }

    private boolean german() { return prefs.getBoolean("germanKeyboard",true); }

    private EditText field(LinearLayout form, String hint, boolean secret) {
        EditText text=new EditText(host);
        text.setHint(hint);
        text.setSingleLine();
        text.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS |
            (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_TEXT_VARIATION_URI));
        text.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        if (german()) GermanKeyboard.attach(host,text,secret);
        form.addView(text,-1,-2);
        return text;
    }

    void search(String current) {
        LinearLayout form=new LinearLayout(host);
        EditText text=field(form,"Channel, team or programme",false);
        text.setText(current);
        text.selectAll();
        AlertDialog dialog=new AlertDialog.Builder(host).setTitle("Search live TV").setView(form)
            .setPositiveButton("Search",(d,i) -> host.navigate("Search",value(text)))
            .setNegativeButton("Cancel",null).show();
        text.setOnEditorActionListener((v,i,e) -> { dialog.getButton(-1).performClick(); return true; });
        text.requestFocus();
    }

    void add() {
        pick("Add source",new String[]{"Xtream Codes","M3U playlist URL"},i -> form(i==0,null));
    }

    private String value(EditText input) { return input.getText().toString().trim(); }

    private void form(boolean xtream, Source existing) {
        ScrollView scroll=new ScrollView(host);
        LinearLayout form=new LinearLayout(host);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(host.dp(18),0,host.dp(18),0);
        scroll.addView(form);
        EditText label=field(form,"Source name",false);
        EditText url=field(form,xtream ? "Server URL with or without /player_api.php" : "M3U URL",!xtream);
        EditText user=field(form,xtream ? "Username" : "XMLTV URL (optional)",!xtream);
        EditText password=xtream ? field(form,"Password",true) : null;
        String type = xtream ? "Xtream Codes" : "M3U playlist";
        if (existing != null) {
            label.setText(existing.label());
            url.setText(existing.url());
            user.setText(xtream ? existing.user() : existing.xml());
            if (xtream) password.setText(existing.pass());
            for (int i=0; i<form.getChildCount(); i++) {
                EditText input=(EditText)form.getChildAt(i);
                input.setSelection(input.length());
                input.setContentDescription(input.getHint());
            }
        }
        AlertDialog dialog=new AlertDialog.Builder(host).setTitle(existing == null ? type : "Edit " + type)
            .setView(scroll).setNegativeButton("Cancel",null).setPositiveButton("Save",null).show();
        dialog.getButton(-1).setOnClickListener(v -> {
            String address=value(url);
            if (xtream) address=xtreamBase(address);
            if (value(label).isEmpty()) { label.setError("Give this source a name"); label.requestFocus(); return; }
            if (!http(address)) { url.setError("Enter an HTTP or HTTPS address"); url.requestFocus(); return; }
            if (xtream && (value(user).isEmpty() || password.length()==0)) {
                host.message("Enter the username and password"); return;
            }
            if (!xtream && user.length()>0 && !http(value(user))) {
                user.setError("Check the XMLTV address"); return;
            }
            Source source=new Source(existing == null ? UUID.randomUUID().toString() : existing.id(),value(label),address,
                xtream ? value(user) : "",xtream ? password.getText().toString() : "",xtream ? "" : value(user));
            if (!source.equals(existing)) sources.put(source);
            dialog.dismiss();
            if (existing == null) host.navigate("Live TV","");
            else host.message("Source saved");
        });
        label.requestFocus();
    }
}
