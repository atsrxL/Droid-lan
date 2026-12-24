package net.droidlan;

import android.content.Context;
import android.content.res.Configuration;

/** Surge iOS-inspired light and OLED-dark color tokens shared across all views. */
final class Palette {
    static final String KEY="appearance";
    static final String[] NAMES={"自动","浅色","深色"};
    final int mode;
    final boolean dark;
    final int ink,sub,muted,stroke,line,action,soft,surface,surface2,tint,tabBg,bg,
            positive,active,mint,negative,negativeBg,caution,amber,neutral,
            teal,tealBg,indigo,indigoBg,orange,purple,violet,lilac,primary;
    Palette(Context context){
        mode=context.getSharedPreferences("display",0).getInt(KEY,0);
        boolean system=(context.getResources().getConfiguration().uiMode&Configuration.UI_MODE_NIGHT_MASK)
                ==Configuration.UI_MODE_NIGHT_YES;
        dark=mode==2||mode==0&&system;
        bg=pick(0xfff2f2f7,0xff000000);
        surface=pick(0xffffffff,0xff1c1c1e);
        surface2=pick(0xffebebf0,0xff2c2c2e);
        tabBg=pick(0xfff9f9fb,0xff141416);
        ink=pick(0xff111113,0xfff5f5f7);
        sub=pick(0xff6c6c70,0xff98989d);
        muted=pick(0xff8e8e93,0xff6e6e73);
        stroke=pick(0xffe2e2e8,0xff2f2f33);
        line=pick(0xffe5e5ea,0xff303034);
        tint=pick(0xffebebf0,0xff2c2c2e);
        neutral=pick(0xff3a3a3c,0xffd1d1d6);
        primary=pick(0xff007aff,0xff0a84ff);
        action=primary;
        soft=pick(0x1f007aff,0x330a84ff);
        active=pick(0xff34c759,0xff30d158);
        positive=pick(0xff1f9d45,0xff30d158);
        mint=pick(0x2134c759,0x2e30d158);
        caution=pick(0xff9c5700,0xffffd180);
        amber=pick(0x22ff9500,0x2eff9f0a);
        negative=pick(0xffff3b30,0xffff453a);
        negativeBg=pick(0x1eff3b30,0x2eff453a);
        teal=pick(0xff00a896,0xff30b0c7);
        tealBg=pick(0x2100a896,0x2e30b0c7);
        indigo=pick(0xff5856d6,0xff6e6ce8);
        indigoBg=pick(0x215856d6,0x336e6ce8);
        orange=pick(0xffff9500,0xffff9f0a);
        purple=pick(0xffaf52de,0xffbf5af2);
        violet=indigo;
        lilac=indigoBg;
    }
    int pick(int light,int night){return dark?night:light;}
    int next(){return (mode+1)%NAMES.length;}
}
