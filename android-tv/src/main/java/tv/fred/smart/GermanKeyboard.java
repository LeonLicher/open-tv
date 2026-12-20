package tv.fred.smart;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.drawable.StateListDrawable;
import android.view.*;
import android.widget.*;
import java.util.*;
import static tv.fred.smart.TvRows.*;

final class GermanKeyboard {
    static final String LETTERS = "1234567890ß" + "qwertzuiopü" + "asdfghjklöä" + "yxcvbnm.:/@";
    static final String SYMBOLS = "!\"§$%&/()=?" + "+*#'-_~,;:." + "<>|\\[]{}@€^" + "°\u0060´£¥%=&/!?";
    private final MainActivity host;
    private final LinearLayout panel;
    private final TextView preview, shift, layout;
    private final List<TextView> keys = new ArrayList<>();
    private final StringBuilder draft;
    private int cursor;
    private boolean upper, symbols, masked;

    static void attach(MainActivity host, EditText field, boolean secret) {
        field.setShowSoftInputOnFocus(false);
        field.setOnClickListener(v -> new GermanKeyboard(host,field,secret));
        field.setOnKeyListener((v,code,event) -> {
            if (code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER &&
                code != KeyEvent.KEYCODE_NUMPAD_ENTER) return false;
            if (event.getAction()==KeyEvent.ACTION_UP && !event.isCanceled()) field.performClick();
            return true;
        });
    }

    private GermanKeyboard(MainActivity host, EditText field, boolean secret) {
        this.host=host;
        masked=secret;
        draft=new StringBuilder(field.getText().toString());
        cursor=draft.length();
        Dialog dialog=new Dialog(host,android.R.style.Theme_Material_NoActionBar_Fullscreen);
        Window window=dialog.getWindow();
        if (secret) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        panel=new LinearLayout(host);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(NAVY);
        panel.setPadding(dp(36),dp(10),dp(36),dp(10));
        TextView header=text(15);
        header.setText(field.getHint()+"     ·     Deutsch   QWERTZ");
        header.setTextColor(MINT);
        panel.addView(header,-1,dp(34));
        preview=text(21);
        preview.setGravity(Gravity.CENTER_VERTICAL);
        preview.setPadding(dp(12),0,dp(12),0);
        preview.setSingleLine();
        preview.setBackground(bg(0xff172c42,dp(8),0,0));
        panel.addView(preview,-1,dp(44));
        for (int i=0; i<4; i++) {
            LinearLayout row=row();
            for (int j=0; j<11; j++) {
                int index=keys.size();
                keys.add(key(row,"",1,() -> {
                    insert(keys.get(index).getText().toString());
                    if (upper) { upper=false; labels(); }
                }));
            }
        }
        LinearLayout tools=row();
        shift=key(tools,"⇧  ABC",2,() -> { upper=!upper; symbols=false; labels(); });
        layout=key(tools,"#+=",2,() -> { symbols=!symbols; upper=false; labels(); });
        key(tools,"←",1,() -> { if (cursor>0) cursor=draft.offsetByCodePoints(cursor,-1); refresh(); });
        key(tools,"Leerzeichen",3,() -> insert(" "));
        key(tools,"→",1,() -> { if (cursor<draft.length()) cursor=draft.offsetByCodePoints(cursor,1); refresh(); });
        key(tools,"⌫",2,this::erase);
        LinearLayout actions=row();
        key(actions,"Abbrechen",2,dialog::dismiss);
        key(actions,"Alles löschen",2,() -> { draft.setLength(0); cursor=0; refresh(); });
        if (secret) {
            TextView reveal=key(actions,"Anzeigen",2,null);
            reveal.setOnClickListener(v -> {
                masked=!masked;
                reveal.setText(masked ? "Anzeigen" : "Verbergen");
                refresh();
            });
        }
        key(actions,"Fertig",3,() -> {
            field.setText(draft.toString());
            field.setSelection(cursor);
            dialog.dismiss();
        });
        labels();
        dialog.setContentView(panel);
        dialog.setOnKeyListener((d,code,event) -> {
            if (code!=KeyEvent.KEYCODE_DEL) return false;
            if (event.getAction()==KeyEvent.ACTION_DOWN) erase();
            return true;
        });
        dialog.show();
        keys.get(11).requestFocus();
        refresh();
    }

    private int dp(int size) { return host.dp(size); }
    private TextView text(int size) {
        TextView view=new TextView(host);
        view.setTextSize(size);
        view.setTextColor(WHITE);
        view.setGravity(Gravity.CENTER);
        return view;
    }

    private LinearLayout row() {
        LinearLayout line=new LinearLayout(host);
        panel.addView(line,new LinearLayout.LayoutParams(-1,0,1));
        return line;
    }

    private TextView key(LinearLayout row,String label,int width,Runnable action) {
        TextView view=text(label.isEmpty()?20:16);
        view.setText(label);
        view.setFocusable(true);
        if (action!=null) view.setOnClickListener(v -> action.run());
        StateListDrawable style=new StateListDrawable();
        int[] focus={android.R.attr.state_focused};
        style.addState(focus,bg(MINT,dp(8),0,0));
        style.addState(new int[]{},bg(0xff1d324b,dp(8),0,0));
        view.setBackground(style);
        view.setTextColor(new ColorStateList(new int[][]{focus,{}},new int[]{NAVY,WHITE}));
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,-1,width);
        lp.setMargins(dp(3),dp(4),dp(3),dp(4));
        row.addView(view,lp);
        return view;
    }

    private void labels() {
        for (int i=0; i<keys.size(); i++) {
            String value=String.valueOf((symbols ? SYMBOLS : LETTERS).charAt(i));
            keys.get(i).setText(upper ? ("ß".equals(value) ? "ẞ" : value.toUpperCase(Locale.GERMAN)) : value);
        }
        shift.setText(upper ? "⇧  abc" : "⇧  ABC");
        layout.setText(symbols ? "abc" : "#+=");
    }

    private void insert(String value) {
        draft.insert(cursor,value);
        cursor+=value.length();
        refresh();
    }

    private void erase() {
        if (cursor==0) return;
        int previous=draft.offsetByCodePoints(cursor,-1);
        draft.delete(previous,cursor);
        cursor=previous;
        refresh();
    }

    private void refresh() {
        String visible=masked ? draft.toString().replaceAll("(?s).","•") : draft.toString();
        int position=masked ? draft.codePointCount(0,cursor) : cursor;
        preview.setText(visible.substring(0,position)+"│"+visible.substring(position));
        preview.post(() -> preview.bringPointIntoView(position+1));
    }
}
