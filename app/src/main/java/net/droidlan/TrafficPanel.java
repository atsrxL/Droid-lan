package net.droidlan;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.ColorDrawable;
import android.text.*;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import net.droidlan.TrafficHistory.Path;
import net.droidlan.TrafficHistory.Record;
import net.droidlan.TrafficService.State;

import static net.droidlan.MainActivity.*;

/** A virtualized, filterable view of this process's most recent system connections. */
final class TrafficPanel {
    static final int NOTIFICATIONS=18;
    private final MainActivity a;
    private final Profile profile;
    final LinearLayout view;
    private final TextView action,clear,state,mode,empty,reset,eraseQuery,warning;
    private final TextView[] labels=new TextView[Path.values().length];
    private final TextView[] counts=new TextView[Path.values().length];
    private final LinearLayout[] filters=new LinearLayout[counts.length];
    private final EditText search;
    private final ListView list;
    private final Entries adapter=new Entries();
    private final SimpleDateFormat clock=new SimpleDateFormat("HH:mm:ss",Locale.US);
    private final Runnable update=()->render(false);
    private final TrafficHistory history=TrafficService.history;
    private TrafficHistory.Result result=new TrafficHistory.Result();
    private AlertDialog dialog;
    private Record inspecting;
    private TextView answer,inspectAction;
    private Path selected=Path.ALL;
    private boolean exactIP;
    private final boolean compact;
    private String actionName;
    // Do not put searches or network destinations into Android's saved-state bundle.
    static final class Filter {
        final String term;
        final Path path;
        final boolean exact;
        final int index,offset;
        Filter(TrafficPanel panel){
            term=panel.search.getText().toString();path=panel.selected;exact=panel.exactIP;
            index=panel.list.getFirstVisiblePosition();
            offset=panel.list.getChildCount()==0?0:panel.list.getChildAt(0).getTop();
        }
    }
    Filter filter(){return new Filter(this);}
    void restore(Filter saved){
        search.setText(saved.term);search.setSelection(saved.term.length());
        selected=saved.path;exactIP=saved.exact;render(false);
        list.setSelectionFromTop(saved.index,saved.offset);
    }

    TrafficPanel(MainActivity activity,Profile p,int edge){
        a=activity;profile=p;
        compact=a.widthAvailable()<310;
        view=a.column();view.setPadding(a.dp(edge),a.dp(a.sh<914?6:9),a.dp(edge),0);
        LinearLayout header=a.row();
        TextView heading=a.text("分流查询",compact?21:24,a.ui.ink,true);
        a.fit(heading,17,compact?21:24);a.add(header,heading,compact?87:98,40);
        a.gap(header,5);
        state=a.text("",11,a.ui.sub,true);
        state.setSingleLine();state.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(state,a.lp(0,36,1));
        action=a.button("开始记录",a.ui.action,a.ui.soft,this::toggle);
        action.setMinHeight(a.dp(40));a.pad(action,compact?7:10,5);action.setTextSize(13);
        clear=a.button("",a.ui.sub,a.ui.surface,this::confirmClear);
        clear.setContentDescription("清空");clear.setTooltipText("清空分流记录");
        clear.setBackground(a.bg(a.ui.surface,13,a.ui.stroke));a.pad(clear,10,0);clear.setMinHeight(a.dp(40));
        a.glyph(clear,"trash",a.ui.sub,20,false);
        header.addView(action);a.gap(header,compact?5:7);a.add(header,clear,40,40);
        a.block(view,header);a.gap(view,12);
        warning=a.text("",13,a.ui.negative,false);a.pad(warning,6,8);a.block(view,warning);
        LinearLayout tools=a.column();a.pad(tools,compact?7:10,compact?7:10);
        tools.setBackground(a.bg(a.ui.surface,22,a.ui.stroke));
        LinearLayout group=a.row();
        for(Path path:Path.values()){
            int i=path.ordinal();
            LinearLayout filter=a.column();filter.setGravity(Gravity.CENTER);
            counts[i]=a.text("0",compact?21:24,color(path),true);
            counts[i].setGravity(Gravity.CENTER);
            filter.addView(counts[i]);a.gap(filter,2);
            TextView label=labels[i]=a.text(path.label,compact?11:12,a.ui.sub,true);
            a.fit(label,8,compact?11:12);
            label.setGravity(Gravity.CENTER);
            a.add(filter,label,FULL,19);
            a.click(filter,()->{selected=path;render(true);});
            filters[i]=filter;
            group.addView(filter,a.lp(0,compact?58:68,path==Path.WG?(compact?1.37f:1.21f):path==Path.ALL||path==Path.DIRECT?.90f:1f));
        }
        a.block(tools,group);a.gap(tools,8);
        LinearLayout field=a.row();field.setBackground(a.bg(a.ui.bg,13,0));
        a.gap(field,12);a.add(field,a.icon("search",a.ui.sub),19,19);a.gap(field,8);
        search=new EditText(a);search.setSingleLine();search.setTextSize(14);
        search.setTextColor(a.ui.ink);search.setHintTextColor(a.ui.sub);search.setHint("搜索域名或 IP");
        search.setContentDescription("搜索域名或 IP");
        search.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setImeOptions(EditorInfo.IME_ACTION_DONE|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        search.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        search.setSaveEnabled(false);search.setBackground(null);a.pad(search,0,0);field.addView(search,a.lp(0,42,1));
        eraseQuery=a.text("×",22,a.ui.sub,false);eraseQuery.setGravity(Gravity.CENTER);
        eraseQuery.setContentDescription("清除搜索");a.click(eraseQuery,()->search.setText(""));
        a.add(field,eraseQuery,40,42);
        search.setOnFocusChangeListener((v,on)->field.setBackground(a.bg(a.ui.bg,13,on?a.ui.action:0)));
        a.block(tools,field);a.block(view,tools);a.gap(view,12);

        LinearLayout feed=a.column();feed.setBackground(a.bg(a.ui.surface,22,a.ui.stroke));a.pad(feed,a.cardPad,1);
        LinearLayout title=a.row();a.add(title,a.icon("pulse",a.ui.action),19,19);a.gap(title,7);
        TextView groupTitle=a.text("系统请求",compact?15:16,a.ui.ink,true);
        a.fit(groupTitle,12,compact?15:16);title.addView(groupTitle,a.lp(0,34,1));
        mode=a.text("",12,a.ui.action,true);a.pad(mode,0,8);a.click(mode,()->a.navigate(3));
        a.glyph(mode,"right",a.ui.action,13,true);title.addView(mode);
        a.add(feed,title,FULL,compact?48:52);a.line(feed);
        list=new ListView(a);list.setAdapter(adapter);list.setDivider(new ColorDrawable(a.ui.line));
        list.setDividerHeight(1);list.setVerticalScrollBarEnabled(false);
        list.setOnItemClickListener((parent,row,position,id)->details(adapter.getItem(position)));
        LinearLayout placeholder=a.column();placeholder.setGravity(Gravity.CENTER);
        empty=a.text("",compact?13:14,a.ui.sub,false);empty.setGravity(Gravity.CENTER);empty.setLineSpacing(a.dp(4),1);
        a.pad(empty,6,12);a.block(placeholder,empty);
        reset=a.button("清除筛选",a.ui.action,a.ui.soft,()->filterIP(""));
        placeholder.addView(reset);
        feed.addView(placeholder,a.lp(FULL,0,1));feed.addView(list,a.lp(FULL,0,1));list.setEmptyView(placeholder);
        view.addView(feed,a.lp(FULL,0,1));a.gap(view,9);
        view.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            // Leave room for results on split screens and while typing in landscape.
            int show=b-t<a.dp(350)?View.GONE:View.VISIBLE;
            if(group.getVisibility()!=show)group.setVisibility(show);
            title.setVisibility(b-t<a.dp(239)?View.GONE:View.VISIBLE);
        });
        search.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(Editable s){exactIP=false;render(true);}
        });
        updateMode();render(true);
    }

    void attach(){TrafficService.listener=update;render(false);}
    void unlisten(){if(TrafficService.listener==update)TrafficService.listener=null;}
    void detach(){
        unlisten();
        if(dialog!=null)dialog.dismiss();
        if(search.hasFocus())a.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(),0);
    }
    void toTop(){list.setSelection(0);}
    void updateMode(){
        String current=TunnelService.address.isEmpty()?"本机网络":TunnelService.policyUnknown?"待确认":RoutingPanel.modeName(TunnelService.effective(profile));
        mode.setText(current);
        mode.setContentDescription("分流配置，"+current);
    }
    private int color(Path p){
        switch(p){case DIRECT:return a.ui.positive;case WG:return a.ui.violet;case OTHER:return a.ui.sub;default:return a.ui.action;}
    }
    private int tint(Path p){
        switch(p){case DIRECT:return a.ui.mint;case WG:return a.ui.lilac;case OTHER:return a.ui.bg;default:return a.ui.soft;}
    }

    private void render(boolean top){
        if(inspecting!=null){
            answer.setText(inspecting.answerText());
            inspectAction.setText(singleAnswer(inspecting)?"查看返回 IP":"查看同 IP 请求");
        }
        int index=list.getFirstVisiblePosition();
        Record anchor=!top&&index>0&&index<result.rows.size()?result.rows.get(index):null;
        int y=list.getChildCount()==0?0:list.getChildAt(0).getTop();
        String query=search.getText().toString();
        result=history.find(query,selected,exactIP);
        for(Path path:Path.values()){
            int i=path.ordinal();
            LinearLayout slot=filters[i];
            boolean active=path==selected;
            int count=result.count(path);
            slot.setVisibility(path!=Path.OTHER||count>0||active?View.VISIBLE:View.GONE);
            counts[i].setText(String.valueOf(count));slot.setSelected(active);
            slot.setContentDescription(path.label+"，"+count+" 条");
            labels[i].setTextColor(active?color(path):a.ui.sub);
            slot.setBackground(active?a.bg(tint(path),14,0):null);
        }
        State status=TrafficService.state;
        boolean live=status==State.RUNNING,starting=status==State.STARTING;
        boolean stopping=status==State.STOPPING;
        String failure=TrafficService.failure;
        warning.setText(failure);
        warning.setVisibility(!failure.isEmpty()&&history.size()>0?View.VISIBLE:View.GONE);
        action.setEnabled(!stopping);
        String name=stopping?"暂停中":starting?"取消":live?"暂停":history.size()>0?"继续记录":"开始记录";
        if(!name.equals(actionName)){
            actionName=name;action.setText(name);action.setContentDescription(name);
            action.setTextColor(a.ui.action);
            if(!compact||live)a.glyph(action,live?"pause":"play",a.ui.action,15,false);
            else action.setCompoundDrawables(null,null,null,null);
        }
        clear.setEnabled(history.size()>0&&!stopping&&!starting);clear.setAlpha(clear.isEnabled()?1f:.42f);
        String statusText=starting?"待授权":live?"记录中":stopping?"暂停中":
                !failure.isEmpty()?"已中断":history.size()>0?"已暂停":"未记录";
        state.setContentDescription(statusText);
        state.setText((live?"● ":"")+statusText);
        state.setTextColor(!failure.isEmpty()?a.ui.negative:live?a.ui.positive:a.ui.sub);
        state.setVisibility(a.widthAvailable()<267?View.INVISIBLE:View.VISIBLE);
        boolean narrowed=selected!=Path.ALL||!query.trim().isEmpty();
        eraseQuery.setVisibility(query.isEmpty()?View.GONE:View.VISIBLE);
        reset.setVisibility(narrowed?View.VISIBLE:View.GONE);
        empty.setText(narrowed?"没有匹配的请求":!failure.isEmpty()?failure:starting?"请在 Root 管理器中授权 Droid LAN":
                live?"正在等待本机新连接…\n可切换到其他应用发起网络请求。":
                "点「开始记录」查看本机 TCP、UDP 和普通 DNS 查询、返回 IP 与实际出口。\n\n需要 Root。切换应用后会继续记录，可在通知栏暂停。仅在内存中保留最近 100 条。");
        adapter.notifyDataSetChanged();
        int next=anchor==null?-1:result.rows.indexOf(anchor);
        if(top)toTop();else if(next>=0)list.setSelectionFromTop(next,y);
    }

    private void filterIP(String value){
        selected=Path.ALL;
        search.setText(value);search.setSelection(value.length());exactIP=!value.isEmpty();
        render(true);
    }
    private void toggle(){
        if(TrafficService.state!=State.IDLE){
            a.startService(new Intent(a,TrafficService.class).setAction(TrafficService.STOP));return;
        }
        if(a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED
                &&!a.getPreferences(Context.MODE_PRIVATE).getBoolean("trafficAsked",false)){
            a.getPreferences(Context.MODE_PRIVATE).edit().putBoolean("trafficAsked",true).apply();
            a.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},NOTIFICATIONS);return;
        }
        begin();
    }
    void begin(){
        if(TrafficService.state!=State.IDLE)return;
        if(a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
            a.toast("通知已关闭，请回到分流查询页暂停记录");
        a.startForegroundService(new Intent(a,TrafficService.class).setAction(TrafficService.START));
    }
    private void confirmClear(){
        a.confirm("清空分流记录？","将移除所有请求和本次记录关联的域名，保留分流设置和运行日志。","取消","清空记录",()->{
            if(TrafficService.state==State.RUNNING)
                a.startService(new Intent(a,TrafficService.class).setAction(TrafficService.CLEAR));
            else history.clear();
            filterIP("");
        });
    }

    private boolean singleAnswer(Record e){
        String ips=e.ips();
        return !ips.isEmpty()&&!ips.contains(",");
    }
    private void details(Record e){
        Sheet sheet=a.sheet("请求详情");
        dialog=sheet.dialog;
        LinearLayout box=sheet.body;
        TextView target=a.text(e.title(),19,a.ui.ink,true);
        target.setTextIsSelectable(true);a.block(box,target);a.gap(box,4);
        a.block(box,a.text(e.subtitle(),13,a.ui.sub,false));
        a.gap(box,16);
        LinearLayout route=a.row();a.pad(route,9,15);int color=color(e.path);
        route.setBackground(a.bg(tint(e.path),17,0));
        String[] titles={"本机",e.path.label,e.device};
        String[] icons={"phone",e.path==Path.WG?"wg":e.path==Path.VX?"vx":e.path==Path.DIRECT?"network":"branch","globe"};
        for(int i=0;i<3;i++){
            if(i!=0)a.add(route,a.icon("right",color),16,16);
            LinearLayout part=a.column();part.setGravity(Gravity.CENTER);
            a.add(part,a.icon(icons[i],color),22,22);a.gap(part,6);
            TextView name=a.text(titles[i],13,color,true);a.fit(name,10,13);name.setGravity(Gravity.CENTER);
            a.add(part,name,FULL,20);a.grow(route,part);
        }
        a.block(box,route);a.gap(box,11);
        sheet.field(e.query()?"查询域名":"关联域名",e.domain.isEmpty()?"未识别":e.domain);
        sheet.field(e.query()?"解析服务器":"目标 IP",e.ip);
        if(e.query()){
            inspecting=e;
            dialog.setOnDismissListener(d->{inspecting=null;answer=inspectAction=null;});
            if(!e.qtype.isEmpty())sheet.field("查询类型",e.qtype);
            answer=sheet.field("返回 IP",e.answerText());
        }
        sheet.field("协议与端口",e.protocol+" · "+e.port);
        sheet.field("源 IP",e.local);sheet.field("实际出口",e.path.label);
        sheet.field("出口接口",e.device);
        if(e.table>0)sheet.field("匹配表项",e.prefix+" · 表 "+e.table);
        if(!e.gateway.isEmpty())sheet.field("下一跳",e.gateway);
        sheet.field("请求时间",new SimpleDateFormat("MM-dd HH:mm:ss",Locale.US).format(new Date(e.time)));
        a.gap(box,8);
        sheet.note("info",e.routeNote()+"\n"+e.domainNote(),a.ui.sub,a.ui.tint);
        TextView filter=sheet.actions(singleAnswer(e)?"查看返回 IP":"查看同 IP 请求",
                ()->filterIP(singleAnswer(e)?e.ips():e.ip),"完成",()->{},false);
        if(e.query())inspectAction=filter;
        sheet.show();
    }

    private final class Entries extends BaseAdapter {
        public int getCount(){return result.rows.size();}
        public Record getItem(int pos){return result.rows.get(pos);}
        public long getItemId(int pos){return pos;}
        @Override public View getView(int pos,View recycled,ViewGroup parent){
            EntryRow row=recycled instanceof EntryRow?(EntryRow)recycled:new EntryRow();
            row.bind(getItem(pos));return row;
        }
    }
    private final class EntryRow extends LinearLayout {
        final TextView target,connection,returned,badge,stamp;
        EntryRow(){
            super(a);setGravity(Gravity.CENTER_VERTICAL);a.pad(this,0,12);
            LinearLayout left=a.column(),right=a.column();right.setGravity(Gravity.END);
            target=a.text("",compact?14:15,a.ui.ink,true);connection=a.text("",compact?11:12,a.ui.sub,false);
            for(TextView t:new TextView[]{target,connection}){
                t.setSingleLine();t.setEllipsize(TextUtils.TruncateAt.END);a.block(left,t);a.gap(left,3);
            }
            returned=a.text("",compact?11:12,a.ui.sub,false);returned.setMaxLines(2);
            returned.setEllipsize(TextUtils.TruncateAt.END);a.block(left,returned);
            a.grow(this,left);a.gap(this,8);
            badge=a.text("",compact?11:12,a.ui.action,true);a.pad(badge,compact?6:8,5);badge.setSingleLine();
            badge.setMaxWidth(a.dp(106));badge.setEllipsize(TextUtils.TruncateAt.END);
            a.add(right,badge,AUTO,AUTO);
            stamp=a.text("",11,a.ui.sub,false);stamp.setSingleLine();a.gap(right,4);a.add(right,stamp,AUTO,AUTO);
            a.add(this,right,AUTO,AUTO);if(!compact){a.gap(this,5);a.add(this,a.icon("right",a.ui.sub),14,14);}
        }
        void bind(Record e){
            target.setText(e.title());connection.setText(e.subtitle());
            returned.setVisibility(e.query()?View.VISIBLE:View.GONE);
            returned.setText(e.query()?"返回 · "+e.answerText().replace("\n","、"):"");
            badge.setText(e.path==Path.OTHER?e.device:e.path.label);badge.setTextColor(color(e.path));
            badge.setBackground(a.bg(tint(e.path),8,0));stamp.setText(clock.format(new Date(e.time)));
        }
    }
}
