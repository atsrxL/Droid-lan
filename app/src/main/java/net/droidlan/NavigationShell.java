package net.droidlan;

import android.animation.ValueAnimator;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.util.ArrayList;
import static net.droidlan.MainActivity.*;

/** The same rail serves as an overlay on phones and reflows the page on tablets. */
final class NavigationShell extends FrameLayout {
    private final MainActivity a;
    private final Palette ui;
    private final LinearLayout page,rail;
    private final ScrollView railScroll;
    private final View shade;
    private FrameLayout theme;
    private final boolean dock;
    private final int collapsed,expanded,touch,slop;
    private final ArrayList<View> labels=new ArrayList<>();
    private final int current;
    private LinearLayout toggle;
    private Artwork arrow;
    private ValueAnimator animation;
    private float startX,startY;
    private boolean tracking,dragging;
    boolean open;

    NavigationShell(MainActivity activity,int tab,boolean expandedInitially){
        super(activity);
        a=activity;ui=a.ui;current=tab;
        dock=a.sw>=760;
        collapsed=a.railWidth;
        touch=a.tablet?50:44;
        expanded=206;
        slop=ViewConfiguration.get(a).getScaledTouchSlop();
        page=a.column();
        page.addView(toolbar(),a.lp(FULL,a.toolbarHeight,0));
        addView(page,new LayoutParams(FULL,FULL));
        shade=new View(a);
        shade.setBackgroundColor(ui.pick(0x44091835,0x81010712));
        shade.setContentDescription("关闭侧栏");
        shade.setOnClickListener(v->setOpen(false,true));
        addView(shade,new LayoutParams(FULL,FULL));
        railScroll=new ScrollView(a);
        railScroll.setFillViewport(true);railScroll.setVerticalScrollBarEnabled(false);
        railScroll.setOverScrollMode(OVER_SCROLL_NEVER);
        GradientDrawable panel=a.bg(ui.surface,20,ui.stroke);
        if(!dock){
            float r=a.dp(20);
            panel.setCornerRadii(new float[]{0,0,r,r,r,r,0,0});
        }
        railScroll.setBackground(panel);
        railScroll.setClipToOutline(true);
        rail=a.column();
        a.pad(rail,(collapsed-touch)/2,0);
        railScroll.addView(rail,new ScrollView.LayoutParams(FULL,AUTO));
        addView(railScroll,new LayoutParams(a.dp(collapsed),FULL,Gravity.START));
        int top=(a.toolbarHeight-touch)/2;
        a.gap(rail,top);
        toggle=item("收起侧栏","open",-1,()->setOpen(!open,true));
        arrow=(Artwork)((FrameLayout)toggle.getChildAt(0)).getChildAt(0);
        a.gap(rail,top+9);
        String[] names={"连接","WireGuard","VXLAN + DHCP","配置","热点桥接","日志"};
        String[] images={"home","wg-layer","vx","settings","hotspot","logs"};
        int[] tabs={0,WG_PAGE,VX_PAGE,3,HOTSPOT,2};
        for(int i=0;i<tabs.length;i++){
            final int dest=tabs[i];
            if(dest==HOTSPOT&&!Profile.hasCellular(a))continue;
            if(i>0)a.gap(rail,dock?12:10);
            item(names[i],images[i],dest,()->{collapseOverlay();a.navigate(dest);});
        }
        a.gap(rail,18);
        rail.addView(new Space(a),a.lp(FULL,0,1));
        View divider=new View(a);divider.setBackgroundColor(ui.stroke);
        LinearLayout.LayoutParams split=a.lp(FULL,1,0);split.setMargins(a.dp(7),0,a.dp(7),a.dp(11));rail.addView(divider,split);
        item("设置","gear",1,()->{collapseOverlay();a.openConnection();});
        a.gap(rail,12);
        LayoutParams placement=new LayoutParams(a.dp(40),a.dp(40),Gravity.TOP|Gravity.END);
        placement.setMarginEnd(a.dp(a.edge));placement.topMargin=a.dp((a.toolbarHeight-40)/2);
        addView(theme,placement);
        setOpen(expandedInitially,false);
    }
    void content(View child){page.addView(child,a.lp(FULL,0,1));}

    private LinearLayout toolbar(){
        LinearLayout bar=a.row();a.pad(bar,a.edge,0);
        int gap=a.sw<370?6:8;
        if(a.sw>340){
            ImageView logo=new ImageView(a);logo.setImageResource(R.drawable.logo);
            int size=a.sw<370?30:36;
            a.add(bar,logo,size,size);a.gap(bar,gap);
        }
        TextView brand=a.text("Droid LAN",a.sw<370?19:a.small?21:23,ui.ink,true);
        brand.setLetterSpacing(-.035f);a.fit(brand,15,a.sw<370?19:a.small?21:23);
        bar.addView(brand,a.lp(0,42,1));a.gap(bar,gap);
        String name=a.profileName();
        TextView profile=a.text(name,a.sw<370?12:13,ui.ink,true);
        profile.setContentDescription("切换配置，"+name);
        profile.setSingleLine();profile.setEllipsize(TextUtils.TruncateAt.END);
        profile.setGravity(Gravity.CENTER);profile.setBackground(a.bg(ui.surface,24,ui.stroke));
        a.pad(profile,a.sw<370?8:10,0);
        profile.setMaxWidth(a.dp(Math.max(86,Math.min(228,a.sw-collapsed-a.edge*2-(a.sw<=340?150:196)))));
        profile.setCompoundDrawablePadding(a.dp(5));
        profile.setCompoundDrawables(a.sw<=410?null:a.icon("home",ui.action).glyph(a.dp(17)),null,
            a.icon("expand",ui.sub).glyph(a.dp(14)),null);
        a.click(profile,a::showProfiles);a.add(bar,profile,AUTO,40);
        a.gap(bar,gap);
        theme=new FrameLayout(a);
        theme.setBackground(a.bg(ui.surface,22,ui.stroke));
        theme.addView(a.icon(new String[]{"auto","sun","moon"}[ui.mode],ui.ink),
                new LayoutParams(a.dp(22),a.dp(22),Gravity.CENTER));
        theme.setContentDescription("外观"+Palette.NAMES[ui.mode]+"，切换为"+Palette.NAMES[ui.next()]);
        theme.setTooltipText("外观 · "+Palette.NAMES[ui.mode]);
        a.click(theme,a::cycleTheme);a.add(bar,new Space(a),40,40);
        return bar;
    }

    private LinearLayout item(String name,String icon,int dest,Runnable listener){
        boolean selected=current==dest;
        int color=selected?ui.action:(dest==-1||dest==1)?ui.neutral:ui.sub;
        LinearLayout control=a.row();control.setSelected(selected);
        control.setContentDescription(name);
        control.setTooltipText(name);
        if(selected)control.setBackground(a.bg(ui.soft,15,0));
        FrameLayout tile=new FrameLayout(a);
        tile.addView(a.icon(icon,color),new LayoutParams(a.dp(23),a.dp(23),Gravity.CENTER));
        a.add(control,tile,touch,touch);
        TextView label=a.text(name,dest<0||dest==VX_PAGE?14:15,color,selected);
        label.setSingleLine();a.pad(label,9,0);labels.add(label);
        control.addView(label,a.lp(0,touch,1));
        a.click(control,listener);a.add(rail,control,FULL,touch);
        return control;
    }

    boolean collapseOverlay(){
        if(!open||dock)return false;
        setOpen(false,true);return true;
    }
    private void setOpen(boolean next,boolean animate){
        if(animation!=null)animation.cancel();
        open=next;
        String label=next?"收起侧栏":"展开侧栏";
        toggle.setContentDescription(label);toggle.setTooltipText(label);
        arrow.setIcon(next?"close":"open");
        for(View v:labels)v.setVisibility(next?VISIBLE:GONE);
        int width=a.dp(next?expanded:collapsed);
        shade.setVisibility(next&&!dock?VISIBLE:GONE);
        page.setImportantForAccessibility(next&&!dock?IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS:IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        if(dock&&animate)a.getSharedPreferences("display",0).edit().putBoolean("railOpen",open).apply();
        if(!animate||!isLaidOut()||!ValueAnimator.areAnimatorsEnabled()){resize(width);return;}
        animation=ValueAnimator.ofInt(railScroll.getWidth(),width);
        animation.setDuration(190);
        animation.addUpdateListener(frame->resize((int)frame.getAnimatedValue()));
        animation.start();
    }
    private void resize(int width){
        LayoutParams params=(LayoutParams)railScroll.getLayoutParams();
        params.width=width;railScroll.setLayoutParams(params);
        LayoutParams position=(LayoutParams)page.getLayoutParams();
        position.setMarginStart(dock?width:a.dp(collapsed));
        page.setLayoutParams(position);
    }
    @Override public boolean onInterceptTouchEvent(MotionEvent event){
        if(event.getActionMasked()==MotionEvent.ACTION_DOWN){
            startX=event.getX();startY=event.getY();dragging=false;
            tracking=startX<=railScroll.getRight()||open&&!dock;
        }else if(tracking&&event.getActionMasked()==MotionEvent.ACTION_MOVE){
            float dx=event.getX()-startX,dy=Math.abs(event.getY()-startY);
            if(dy>slop&&dy>Math.abs(dx))tracking=false;
            if(Math.abs(dx)>slop&&Math.abs(dx)>dy*1.5f&&(open?dx<0:dx>0)){
                dragging=true;return true;
            }
        }
        return super.onInterceptTouchEvent(event);
    }
    @Override public boolean onTouchEvent(MotionEvent event){
        if(!dragging)return super.onTouchEvent(event);
        if(event.getActionMasked()==MotionEvent.ACTION_UP){
            float dx=event.getX()-startX;
            if(Math.abs(dx)>a.dp(28))setOpen(dx>0,true);
            dragging=false;
        }else if(event.getActionMasked()==MotionEvent.ACTION_CANCEL)dragging=false;
        return true;
    }
    @Override protected void onDetachedFromWindow(){
        if(animation!=null)animation.cancel();
        super.onDetachedFromWindow();
    }
}
