package net.droidlan;

import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import static net.droidlan.MainActivity.*;
import static net.droidlan.TunnelService.*;

/** Surge iOS-style shell: compact top bar with profile switcher & theme cycle, plus bottom tab bar. */
final class NavigationShell extends LinearLayout {
    private final MainActivity a;
    private final Palette ui;
    private final int current;
    private final FrameLayout bodyHost;
    private final View profileDot;
    private final View hotspotDot;
    private int lastDotColor;
    private int lastBridgeVis=-1;

    NavigationShell(MainActivity activity,int tab){
        super(activity);
        a=activity;ui=a.ui;current=tab;
        setOrientation(VERTICAL);
        setBackgroundColor(ui.bg);

        addView(toolbar(),a.lp(FULL,a.toolbarHeight,0));
        View topLine=new View(a);topLine.setBackgroundColor(ui.line);
        addView(topLine,a.lp(FULL,1,0));

        bodyHost=new FrameLayout(a);
        addView(bodyHost,a.lp(FULL,0,1));

        // Hide bottom tabs only on the pushed tunnel editor page (page == 1).
        if(tab!=1){
            View bottomLine=new View(a);bottomLine.setBackgroundColor(ui.line);
            addView(bottomLine,a.lp(FULL,1,0));
            addView(tabBar(),a.lp(FULL,a.tablet?64:58,0));
        }
        profileDot=findViewWithTag("profile-dot");
        hotspotDot=findViewWithTag("hotspot-dot");
        syncStatus();
    }

    void content(View child){
        bodyHost.removeAllViews();
        bodyHost.addView(child,new FrameLayout.LayoutParams(FULL,FULL));
    }

    void syncStatus(){
        if(profileDot!=null){
            int c=a.atHome()?ui.primary:
                    (!busy||waiting)&&!HomeWatch.warning(a.watchState()).isEmpty()?ui.orange:
                    !address.isEmpty()?ui.active:
                    wgOnly()?ui.teal:
                    busy&&phase.startsWith("热点已隔离")?ui.negative:ui.muted;
            if(c!=lastDotColor){
                lastDotColor=c;
                profileDot.setBackground(a.bg(c,4,0));
            }
        }
        if(hotspotDot!=null){
            int vis=bridging()?VISIBLE:GONE;
            if(vis!=lastBridgeVis){
                lastBridgeVis=vis;
                hotspotDot.setVisibility(vis);
            }
        }
    }

    private LinearLayout toolbar(){
        LinearLayout bar=a.row();
        bar.setBackgroundColor(ui.bg);
        a.pad(bar,a.edge,0);
        int gap=a.sw<370?6:8;

        String heading=current==0?"Droid LAN":
                current==WG_PAGE||current==VX_PAGE?"隧道分层":
                current==HOTSPOT?"热点桥接":
                current==3?"配置":
                current==2?"运行日志":"隧道配置";
        TextView brand=a.text(heading,a.sw<370?19:a.tablet?23:21,ui.ink,true);
        brand.setLetterSpacing(-.025f);
        a.fit(brand,15,a.sw<370?19:a.tablet?23:21);
        bar.addView(brand,a.lp(0,40,1));
        a.gap(bar,gap);

        if(current==HOTSPOT){
            TextView tag=a.text("实验预览",11,ui.caution,true);
            a.pad(tag,7,4);tag.setBackground(a.bg(ui.amber,6,0));
            bar.addView(tag);a.gap(bar,gap);
        }

        // Surge top profile chip with live status dot
        LinearLayout chip=a.row();
        chip.setBackground(a.bg(ui.surface,16,ui.stroke));
        chip.setContentDescription("切换配置，"+a.profileName());
        a.pad(chip,a.sw<370?8:10,0);
        View dot=new View(a);dot.setTag("profile-dot");dot.setBackground(a.bg(ui.muted,4,0));
        a.add(chip,dot,7,7);a.gap(chip,6);
        TextView name=a.text(a.profileName(),a.sw<370?12:13,ui.ink,true);
        name.setSingleLine();name.setEllipsize(TextUtils.TruncateAt.END);
        name.setMaxWidth(a.dp(Math.max(76,Math.min(180,a.sw-a.edge*2-(a.sw<=340?175:210)))));
        chip.addView(name,a.lp(AUTO,32,0));
        a.gap(chip,4);
        a.add(chip,a.icon("expand",ui.sub),13,13);
        a.click(chip,a::showProfiles);
        a.add(bar,chip,AUTO,32);

        a.gap(bar,gap);
        FrameLayout theme=new FrameLayout(a);
        theme.setBackground(a.bg(ui.surface,16,ui.stroke));
        theme.addView(a.icon(new String[]{"auto","sun","moon"}[ui.mode],ui.ink),
                new FrameLayout.LayoutParams(a.dp(17),a.dp(17),Gravity.CENTER));
        theme.setContentDescription("外观"+Palette.NAMES[ui.mode]+"，切换为"+Palette.NAMES[ui.next()]);
        theme.setTooltipText("外观 · "+Palette.NAMES[ui.mode]);
        a.click(theme,a::cycleTheme);
        a.add(bar,theme,32,32);
        return bar;
    }

    private LinearLayout tabBar(){
        LinearLayout outer=a.row();
        outer.setBackgroundColor(ui.tabBg);
        outer.setGravity(Gravity.CENTER);
        LinearLayout row=a.row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        int maxBar=a.tablet?560:FULL;
        outer.addView(row,a.lp(maxBar,FULL,a.tablet?0:1));

        boolean cellular=Profile.hasCellular(a);
        addTab(row,"概览","连接","home",0,current==0,false);
        addTab(row,"隧道","隧道分层","vx",a.lastLayerPage(),current==WG_PAGE||current==VX_PAGE,false);
        if(cellular)addTab(row,"热点","热点桥接","hotspot",HOTSPOT,current==HOTSPOT,true);
        addTab(row,"日志","日志","logs",2,current==2,false);
        addTab(row,"配置","配置","settings",3,current==3,false);
        return outer;
    }

    private void addTab(LinearLayout parent,String label,String desc,String iconName,int dest,boolean selected,boolean hasDot){
        int color=selected?ui.action:ui.muted;
        LinearLayout item=a.column();
        item.setGravity(Gravity.CENTER);
        item.setSelected(selected);
        item.setContentDescription(desc);
        item.setTooltipText(desc);

        FrameLayout glyphWrap=new FrameLayout(a);
        glyphWrap.addView(a.icon(iconName,color),new FrameLayout.LayoutParams(a.dp(21),a.dp(21),Gravity.CENTER));
        if(hasDot){
            View dot=new View(a);dot.setTag("hotspot-dot");dot.setBackground(a.bg(ui.active,3,0));
            FrameLayout.LayoutParams dp=new FrameLayout.LayoutParams(a.dp(6),a.dp(6),Gravity.TOP|Gravity.END);
            dp.topMargin=a.dp(1);dp.setMarginEnd(a.dp(1));
            dot.setVisibility(GONE);
            glyphWrap.addView(dot,dp);
        }
        a.add(item,glyphWrap,28,24);
        TextView title=a.text(label,10,color,selected);
        title.setGravity(Gravity.CENTER);
        title.setSingleLine();
        title.setTypeface(Typeface.create(Typeface.SANS_SERIF,selected?700:550,false));
        a.add(item,title,AUTO,AUTO);
        a.click(item,()->a.navigate(dest));
        parent.addView(item,a.lp(0,FULL,1));
    }
}
