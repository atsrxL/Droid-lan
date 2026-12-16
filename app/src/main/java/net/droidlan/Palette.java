package net.droidlan;

import android.content.Context;
import android.content.res.Configuration;

/** Surface, type and state colors shared by the native views and the Design canvas. */
final class Palette {
    static final String KEY="appearance";
    static final String[] NAMES={"自动","浅色","深色"};
    final int mode;
    final boolean dark;
    final int ink,sub,stroke,line,action,soft,surface,tint,bg,positive,mint,negative,negativeBg,
            caution,amber,neutral,violet,lilac,primary;
    Palette(Context context){
        mode=context.getSharedPreferences("display",0).getInt(KEY,0);
        boolean system=(context.getResources().getConfiguration().uiMode&Configuration.UI_MODE_NIGHT_MASK)
                ==Configuration.UI_MODE_NIGHT_YES;
        dark=mode==2||mode==0&&system;
        bg=pick(0xfff3f6fb,0xff0b1018);
        surface=pick(0xffffffff,0xff161e2a);
        ink=pick(0xff102038,0xffeef3fc);
        sub=pick(0xff5f7088,0xffa6b6ce);
        stroke=pick(0xffe0e7f2,0xff293649);
        line=pick(0xffe9eef6,0xff283548);
        tint=pick(0xfff1f4f9,0xff202b3c);
        neutral=pick(0xff40506a,0xffcfdbef);
        primary=0xff285af2;
        action=pick(primary,0xff98aff9);
        soft=pick(0xffe9effe,0xff1f2f4b);
        positive=pick(0xff067b65,0xff67e4d0);
        mint=pick(0xffe5f3f0,0xff153331);
        caution=pick(0xff9f4904,0xffffc477);
        amber=pick(0xfffff7e9,0xff31271d);
        negative=pick(0xffb33c2b,0xffffa79d);
        negativeBg=pick(0xfffff0ed,0xff462628);
        violet=pick(0xff7641b6,0xffcfb4ff);
        lilac=pick(0xfff4edff,0xff342653);
    }
    int pick(int light,int night){return dark?night:light;}
    int next(){return (mode+1)%NAMES.length;}
}
