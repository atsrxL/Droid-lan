package net.droidlan;

import android.app.StatusBarManager;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.drawable.Icon;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;
import java.util.HashSet;
import java.util.Set;
import static net.droidlan.TunnelService.*;

/** SystemUI binds these non-active tiles while the panel is visible. */
public abstract class LanTile extends TileService {
    public static final class Phone extends LanTile {}
    public static final class Hotspot extends LanTile {}
    private static final Set<LanTile> visible=new HashSet<>();
    private static String label(boolean ap){return ap?"热点 + 本机 DHCP":"本机 DHCP";}
    static void add(MainActivity a,boolean ap){
        try{
            a.getSystemService(StatusBarManager.class).requestAddTileService(
                    new ComponentName(a,ap?Hotspot.class:Phone.class),label(ap),
                    Icon.createWithResource(a,ap?R.drawable.ap_connected:R.drawable.tunnel_connected),
                    a.getMainExecutor(),result->{
                        if(a.isDestroyed())return;
                        if(result==StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED)a.toast("磁贴已在快捷设置中");
                        else if(result==StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED)a.toast("磁贴已添加");
                        else if(result!=StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED)a.toast("请在系统快捷设置中编辑并添加磁贴");
                    });
        }catch(RuntimeException unsupported){a.toast("请在系统快捷设置中编辑并添加磁贴");}
    }

    @Override public void onStartListening(){super.onStartListening();visible.add(this);displayed=null;render();}
    @Override public void onStopListening(){visible.remove(this);super.onStopListening();}
    @Override public void onDestroy(){visible.remove(this);super.onDestroy();}
    static void refresh(){for(LanTile tile:visible)tile.render();}

    enum Action { DISABLED, CONNECT, UPGRADE, START_AP, BRIDGE, STOP_AP, STOP_ALL }
    static final class State {
        final Action action;
        final String detail;
        final int state;
        State(Action action,String detail){
            this.action=action;this.detail=detail;
            state=action==Action.DISABLED?Tile.STATE_UNAVAILABLE:
                    action==Action.STOP_ALL||action==Action.STOP_AP?Tile.STATE_ACTIVE:Tile.STATE_INACTIVE;
        }
    }
    static State state(Context context,boolean ap){
        return state(context,ap,null);
    }
    static State state(Context context,boolean ap,Profile saved){
        if(checking||restarting)return new State(Action.DISABLED,"请稍候");
        if(sharedIsolated)return new State(Action.DISABLED,"请先结束隔离");
        Profile live=effective(null);
        if(busy&&live!=null&&live.sharedBridge())return new State(Action.DISABLED,"请在应用内管理共享桥接");
        LocalApService.Session session=LocalApService.session();
        if(ap){
            if(LocalApService.loading())return new State(Action.STOP_AP,"正在读取热点配置");
            if(session==null&&!LocalApService.supported(context))return new State(Action.DISABLED,"需要 Android 17 蜂窝设备");
            if(session!=null&&usesOwner(LocalApService.ownerId())){
                String detail=address.isEmpty()?phase:HotspotPanel.ready(hotspotReport)?address:HotspotPanel.summary();
                // Release just the radio reservation, as on the hotspot page.
                return new State(Action.STOP_AP,detail);
            }
            if(session!=null&&(session.pending||!session.active()||session.padMate!=null))return new State(Action.STOP_AP,"正在启动热点");
            if(session!=null&&session.fromTile&&!session.bridgeError.isEmpty())
                return new State(Action.STOP_AP,"桥接失败，点按关闭热点");
            if(busy&&!waiting&&!wgOnly()&&address.isEmpty())return new State(Action.DISABLED,"请等待本机连接");
        }else if(busy&&!wgOnly()){
            return new State(Action.STOP_ALL,bridging()?"关闭时同时停止热点":address.isEmpty()?phase:address);
        }
        Profile p=saved==null?new Profile(context):saved;
        if(ap&&p.sharedBridge())return new State(Action.DISABLED,"请先停用系统共享桥接");
        if(!connectionProblem(context,p).isEmpty())return new State(Action.DISABLED,"请先检查隧道配置");
        if(ap)return new State(session==null?Action.START_AP:Action.BRIDGE,
                session==null?p.name():session.bridgeError.isEmpty()?"启用桥接":"重试桥接");
        if(wgOnly()&&wgChanged(context,p))return new State(Action.DISABLED,"请先应用 WireGuard 配置");
        return new State(wgOnly()?Action.UPGRADE:Action.CONNECT,wgOnly()?"已连接 WG":p.name());
    }
    private String displayed;
    private void render(){
        boolean ap=this instanceof Hotspot;
        Tile tile=getQsTile();
        if(tile==null)return;
        State next=state(this,ap);
        String key=next.state+"|"+next.detail;
        if(key.equals(displayed))return;
        tile.setLabel(label(ap));tile.setState(next.state);tile.setSubtitle(next.detail);
        tile.setContentDescription(label(ap)+"，"+next.detail);
        tile.updateTile();displayed=key;
    }
    @Override public void onClick(){
        super.onClick();
        Runnable toggle=()->{
            try{toggle(this,this instanceof Hotspot);}
            catch(RuntimeException blocked){Toast.makeText(this,"系统限制后台操作，请打开 Droid LAN",Toast.LENGTH_LONG).show();}
            render();
        };
        if(isLocked())unlockAndRun(toggle);else toggle.run();
    }
    static void toggle(Context context,boolean ap){
        perform(context,state(context,ap));
    }
    static void perform(Context context,State next){
        switch(next.action){
            case CONNECT:send(context,START);break;
            case UPGRADE:send(context,VX_START);break;
            case START_AP:LocalApService.quickStart(context,true);break;
            case BRIDGE:LocalApService.session().bridge(context,Profile.selected(context));break;
            case STOP_AP:LocalApService.stop(context);break;
            case STOP_ALL:send(context,STOP);break;
            case DISABLED:break;
        }
    }
}
