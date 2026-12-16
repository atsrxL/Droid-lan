package net.droidlan;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Map;
import static net.droidlan.RouterConfig.Mode.*;

public final class QuickCliTest {
    private static void check(boolean ok,String message){
        if(!ok)throw new AssertionError(message);
    }
    private static void reject(Profile p,SharedPreferences prefs,RouterConfig.Mode mode){
        try{
            RouterSettings.script(p,prefs,mode);
            throw new AssertionError("Unexpected script for "+mode);
        }catch(RouterConfig.Invalid expected){}
    }
    public static void main(String[] args)throws Exception{
        Context ctx=new Context();
        Profile home=new Profile(ctx);
        home.generate();
        Profile router=Profile.fresh(ctx);
        router.generate();
        String[] fields={"vpn.example.org",router.publicKey(),"51999","10.20.20.210","10.20.20.1","210","4789","1360"};
        System.arraycopy(fields,0,home.v,0,fields.length);
        home.save();
        SharedPreferences prefs=home.wizard(ctx);
        reject(home,prefs,WG_ONLY);
        reject(home,prefs,VX_ONLY);
        // A saved 0.3.0 profile has no explicit creation mode and may also have unfinished drafts.
        prefs.edit().putString("saved8","WG.20.1").putString("saved11","24").putString("saved14","12121")
            .putString("saved13","WAN").putBoolean("rules",true).putBoolean("wg.rules",false)
            .putString("wg.draft8","draft-wg").putString("vx.draft9","draft-vx").commit();
        reject(home,prefs,VX_ONLY);
        prefs.edit().putString("saved9","vx-droid-x70").putString("saved10","Bridge.Lan").putString("saved12","123").commit();
        Map<String,?> before=prefs.getAll();
        String wg=RouterSettings.script(home,prefs,WG_ONLY),vx=RouterSettings.script(home,prefs,VX_ONLY);
        check(wg.contains("interface=\"WG.20.1\"")&&wg.contains("listen-port] != 12121")&&wg.contains(home.publicKey())
                &&wg.contains(router.publicKey())&&wg.contains("allowed-address=10.20.20.210/32"),"existing WG");
        check(!wg.contains("/interface/wireguard/add")&&!wg.contains("/interface/vxlan")&&!wg.contains("/ip/firewall"),"WG scope");
        check(vx.contains("vx-droid-x70")&&vx.contains("vni=210 port=4789")&&vx.contains("remote-ip=10.20.20.210")
                &&vx.contains("bridge=\"Bridge.Lan\"")&&vx.contains("pvid=123")&&vx.contains("/ip/firewall/filter/add"),"VX scope");
        check(!vx.contains("peers/add")&&!vx.contains(home.publicKey())&&!vx.contains("draft-")&&!wg.contains("draft-"),"draft isolation");
        check(before.equals(prefs.getAll()),"quick copy changed wizard state");
        // The VX wizard was opened with a different, unsaved WireGuard address in the editor.
        RouterConfig draft=new RouterConfig();
        draft.v=fields.clone();
        draft.v[3]="10.20.20.215";
        RouterSettings.load(draft,prefs,VX_ONLY);
        RouterSettings.save(prefs,draft,VX_ONLY,home);
        Profile reopened=new Profile(ctx);
        check(reopened.v[3].equals(fields[3]),"VX saved the WG draft");
        check(RouterSettings.script(reopened,prefs,VX_ONLY).equals(draft.script(VX_ONLY)),"VX quick copy lost its address");
        check(RouterSettings.script(reopened,prefs,WG_ONLY).equals(wg),"VX changed WG CLI");
        // Manual WG configuration has no saved RouterOS interface or prefix yet.
        Context manual=new Context();
        Profile initial=new Profile(manual);
        initial.generate();
        System.arraycopy(fields,0,initial.v,0,8);
        initial.save();
        SharedPreferences params=initial.wizard(manual);
        RouterConfig first=new RouterConfig();
        first.v=fields.clone();first.wg="wg-before";
        RouterSettings.save(params,first,VX_ONLY,initial);
        String oldVX=first.script(VX_ONLY);
        for(int field:new int[]{3,4,8,11})
            check(params.getAll().containsKey("vx.saved"+field),"incomplete VX context");
        // Reproduce a partial snapshot created by 0.4.0 before replacing the WG profile.
        params.edit().remove("vx.saved3").remove("vx.saved4").apply();
        RouterConfig later=new RouterConfig();
        later.v=fields.clone();later.wg="wg-after";later.prefix="26";
        later.v[3]="10.21.21.4";later.v[4]="10.21.21.1";
        RouterSettings.save(params,later,WG_ONLY,initial);
        System.arraycopy(later.v,0,initial.v,0,5);
        initial.save();
        check(RouterSettings.script(new Profile(manual),params,VX_ONLY).equals(oldVX),"mixed old VX interface and new WG IP");
        RouterSettings.save(params,later,VX_ONLY,initial);
        for(int field:new int[]{3,4,8,11})
            check(!params.getAll().containsKey("vx.saved"+field),"matched WG should clear overrides");
        prefs.edit().putBoolean("savedExisting",false).putBoolean("vx.rules",false).commit();
        check(RouterSettings.script(home,prefs,WG_ONLY).contains("/interface/wireguard/add"),"create mode");
        check(!RouterSettings.script(home,prefs,VX_ONLY).contains("/ip/firewall"),"VX firewall");
        prefs.edit().putString("saved10","bad\"; /log/info").commit();
        reject(home,prefs,VX_ONLY);
        ProfileArchive.create(ctx,"Office",null);
        Profile office=new Profile(ctx);
        reject(office,office.wizard(ctx),WG_ONLY);
        office.v[0]="office.example.org";office.v[1]=router.publicKey();
        office.wizard(ctx).edit().putString("saved8","wg-office").putString("saved11","24").commit();
        String other=RouterSettings.script(office,office.wizard(ctx),WG_ONLY);
        check(other.contains("wg-office")&&other.contains(office.publicKey())&&!other.contains(home.publicKey()),"wrong profile");
        System.out.println("QuickCliTest passed");
    }
}
