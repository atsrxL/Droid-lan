package net.droidlan;

import android.content.SharedPreferences;
import static net.droidlan.RouterConfig.*;

/** Saved RouterOS parameters belong to one profile. Wizard drafts are deliberately separate. */
final class RouterSettings {
    private RouterSettings(){}
    private static final int[] VX_CONTEXT={3,4,WG,PREFIX};

    static String prefix(Mode mode){
        return mode==Mode.WG_ONLY?"wg.":mode==Mode.VX_ONLY?"vx.":"";
    }

    static void load(RouterConfig c,SharedPreferences prefs,Mode mode){
        RouterConfig defaults=new RouterConfig();
        for(int i=WG;i<CLIENT;i++)c.set(i,prefs.getString("saved"+i,defaults.value(i)));
        if(mode==Mode.VX_ONLY){
            for(int i:VX_CONTEXT)c.set(i,prefs.getString("vx.saved"+i,c.value(i)));
        }
        c.firewall=prefs.getBoolean(prefix(mode)+"rules",prefs.getBoolean("rules",true));
    }

    // 0.4.0 saved only individual differences. Complete that snapshot before the WG values change.
    static void preserveTarget(SharedPreferences prefs,Profile saved){
        int count=0;
        for(int i:VX_CONTEXT)if(prefs.getString("vx.saved"+i,null)!=null)count++;
        if(count==0||count==VX_CONTEXT.length)return;
        RouterConfig target=new RouterConfig();
        target.v=saved.v.clone();
        load(target,prefs,Mode.VX_ONLY);
        SharedPreferences.Editor edit=prefs.edit();
        for(int i:VX_CONTEXT)edit.putString("vx.saved"+i,target.value(i));
        edit.apply();
    }

    static void save(SharedPreferences prefs,RouterConfig c,Mode mode,Profile saved){
        if(mode==Mode.WG_ONLY)preserveTarget(prefs,saved);
        SharedPreferences.Editor edit=prefs.edit().putBoolean(prefix(mode)+"rules",c.firewall);
        if(mode==Mode.BOTH)edit.remove("wg.rules").remove("vx.rules");
        if(mode!=Mode.VX_ONLY)edit.putBoolean("savedExisting",c.existing);
        for(int i=WG;i<CLIENT;i++){
            boolean wgField=i==WG || i==PREFIX || i==WAN || i==LISTEN;
            if(mode==Mode.VX_ONLY && wgField || mode==Mode.WG_ONLY && !wgField)continue;
            edit.putString("saved"+i,c.value(i));
        }
        // A VXLAN target is one tunnel. Never combine its old interface with a new pair of IPs.
        if(mode!=Mode.WG_ONLY){
            boolean separate=false;
            if(mode==Mode.VX_ONLY)for(int i:VX_CONTEXT){
                String shared=i<WG?saved.v[i]:prefs.getString("saved"+i,null);
                if(!c.value(i).equals(shared))separate=true;
            }
            for(int i:VX_CONTEXT){
                if(separate)edit.putString("vx.saved"+i,c.value(i));
                else edit.remove("vx.saved"+i);
            }
        }
        edit.apply();
    }

    static String script(Profile profile,SharedPreferences prefs,Mode mode){
        RouterConfig c=new RouterConfig();
        c.v=profile.v.clone();
        c.clientKey=profile.publicKey();
        load(c,prefs,mode);
        // Older profiles recorded the router key but not the creation mode.
        c.existing=prefs.getBoolean("savedExisting",!c.v[1].isEmpty());
        boolean vx=mode==Mode.VX_ONLY;
        String wg=prefs.getString("saved"+WG,null);
        if(vx)wg=prefs.getString("vx.saved"+WG,wg);
        if(wg==null || vx && (prefs.getString("saved"+VX,null)==null || prefs.getString("saved"+BRIDGE,null)==null))
            throw new Invalid(WG,"请先在下方的"+(vx?" VXLAN ":" WireGuard ")+"向导中保存路由器参数");
        return c.script(mode);
    }
}
