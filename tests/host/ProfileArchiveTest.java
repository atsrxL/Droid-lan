package net.droidlan;

import java.util.*;
import java.nio.charset.StandardCharsets;
import android.content.Context;
import org.json.*;
import static net.droidlan.RouterConfig.Mode.*;

public final class ProfileArchiveTest {
    private static void ok(boolean value,String label){
        if(!value)throw new AssertionError(label);
    }
    private static Profile findByName(Context ctx,String name){
        for(String id:Profile.ids(ctx)){
            Profile p=new Profile(ctx,id);
            if(p.name().equals(name))return p;
        }
        throw new AssertionError("missing profile: "+name);
    }
    private static void reject(Context ctx,byte[] data,char[] pass)throws Exception{
        List<String> ids=Profile.ids(ctx);String old=Profile.selected(ctx);
        try{
            ProfileArchive.importProfiles(ctx,data,pass);
            throw new AssertionError("accepted invalid backup");
        }catch(Exception expected){
            ok(ids.equals(Profile.ids(ctx))&&old.equals(Profile.selected(ctx)),"partial import");
        }
    }
    public static void main(String[] args)throws Exception{
        Context ctx=new Context();
        ctx.getSharedPreferences("home",0).edit().putString("cfg0","vpn.example.org")
                .putString("cfg5","1122").putBoolean("discovery",true).commit();
        ctx.getSharedPreferences("router-wizard",0).edit().putString("saved8","WG.20.1")
                .putBoolean("rules",false).putString("vx.draft9","draft-test")
                .putString("wg.draft0",new String(new char[8193]).replace('\0','a'))
                .putString("wg.source",new String(new char[8400]).replace('\0','b')).putInt("vx.step",1).commit();
        Profile home=new Profile(ctx);
        ok(home.id.equals("home")&&home.v[5].equals("1122"),"legacy migration");
        ok(!home.keepWG&&home.wgRoutes.isEmpty(),"safe defaults");
        for(String invalid:new String[]{"0.0.0.0/0","10.0.1.1/24","127.0.0.1","224.0.0.0/4",
                "1.2.3.4/33","10.1.1.1,10.1.0.0/16","1.2.3.4\nSTOP","1.2.3.4/32,1.2.3.4","10.60.0.0/16,10.60.2.0/24"}){
            try{Profile.routes(invalid);throw new AssertionError(invalid);}catch(IllegalArgumentException expected){}
        }
        String networks="10.60.0.0/16,172.20.1.5/32";
        ok(home.saveWGOptions(true,"10.60.0.0/16,172.20.1.5")&&home.wgRoutes.equals(networks),"CIDR conversion");
        home.ensureIdentity();
        String pub=home.publicKey(),mac=home.mac(),secret=home.secret();
        home.ensureIdentity();
        ok(home.publicKey().equals(pub),"legacy identity");
        home.v[1]=Profile.b64(new byte[]{1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,29,30,31,32});
        home.save();
        Profile reloaded=new Profile(ctx);
        String wg=home.v[3]+" "+home.v[4]+" 198.51.100.1 "+home.v[2]+" "+home.v[1];
        ok(reloaded.valid()&&reloaded.args("198.51.100.1",true).equals(wg),"WG fields");
        ok(reloaded.args("198.51.100.1",false).equals(wg+" 1122 4789 1360 "+mac),"full fields");
        reloaded.v[5]="0";
        ok(!reloaded.valid()&&reloaded.validWG(),"standalone WG is independent of VNI");
        ok(Profile.network(home,ctx).equals("10.10.0.1/32"),"default peer route");
        ok(Profile.contains("10.10.0.0/24","10.10.0.210")&&!Profile.contains("10.10.0.0/24","10.10.1.1"),"peer network");
        RouterConfig config=new RouterConfig();
        config.v=home.v.clone();config.clientKey=pub;
        config.wg="WG.20.1";config.firewall=false;config.existing=false;
        RouterSettings.save(home.wizard(ctx),config,BOTH,home);
        String wgCli=config.script(WG_ONLY);
        config.wg="wg-for-vx";config.prefix="26";config.v[3]="10.22.1.3";config.v[4]="10.22.1.1";
        config.bridge="lan-other";config.firewall=true;
        RouterSettings.save(home.wizard(ctx),config,VX_ONLY,home);
        String vxCli=config.script(VX_ONLY);
        ok(wgCli.equals(RouterSettings.script(home,home.wizard(ctx),WG_ONLY)),"VX wizard changed WG CLI");
        ok(vxCli.equals(RouterSettings.script(home,home.wizard(ctx),VX_ONLY)),"VX wizard lost separate tunnel details");
        ProfileArchive.create(ctx,"工作室",null);
        Profile work=new Profile(ctx);
        ok(!work.publicKey().equals(pub)&&!work.mac().equals(mac),"new identity");
        ok(work.wizard(ctx).getAll().isEmpty(),"draft leakage");
        work.v[5]="7788";work.save();
        ok(!home.hotspot&&!work.hotspot,"hotspot defaults off");
        home.hotspot=true;home.save();
        ok(!new Profile(ctx,home.id).localBridge,"legacy hotspot uses shared mode");
        home.localBridge=true;
        home.save();
        ProfileArchive.create(ctx,"第二个 VNI",home);
        Profile copy=new Profile(ctx);
        ok(copy.keepWG&&copy.wgRoutes.equals(networks)&&work.wgRoutes.isEmpty(),"independent routes");
        ok(!copy.hotspot&&!copy.localBridge&&new Profile(ctx,home.id).localBridge,"hotspot permission is profile-local");
        ok(copy.secret().equals(secret)&&copy.mac().equals(mac),"duplicate identity");
        ok(copy.wizard(ctx).getString("saved8","").equals("WG.20.1")&&!copy.wizard(ctx).getBoolean("rules",true),"copied router parameters");
        ok(copy.wizard(ctx).getString("vx.draft9",null)==null,"copied draft");
        ok(vxCli.equals(RouterSettings.script(copy,copy.wizard(ctx),VX_ONLY)),"copied CLI");
        RouterConfig combined=new RouterConfig();
        combined.v=copy.v.clone();combined.clientKey=copy.publicKey();
        combined.existing=true;
        RouterSettings.save(copy.wizard(ctx),combined,BOTH,copy);
        ok(combined.script(VX_ONLY).equals(RouterSettings.script(copy,copy.wizard(ctx),VX_ONLY)),"stale VX overrides");
        copy.v[5]="345";copy.save();
        Profile.publish(ctx,Profile.ids(ctx),home.id);
        ok(new Profile(ctx).v[5].equals("1122"),"cross-profile write");
        ok(new Profile(ctx,work.id).v[5].equals("7788"),"work profile isolation");
        ok(new Profile(ctx,copy.id).v[5].equals("345"),"copy profile isolation");
        byte[] plain=ProfileArchive.exportProfiles(ctx,null);
        String json=new String(plain,StandardCharsets.UTF_8);
        ok(!json.contains(secret)&&!json.contains(mac)&&!json.contains("draft-test")&&!json.contains("privateKey"),"unsafe template");
        ok(json.contains("WG.20.1")&&json.contains("工作室")&&!json.contains("\"routing\""),"missing saved values");
        char[] pass="a strong passphrase 备份".toCharArray();
        byte[] full=ProfileArchive.exportProfiles(ctx,pass);
        ok(!new String(full,StandardCharsets.ISO_8859_1).contains(secret),"private key visible");
        Context restored=new Context();
        DeviceKey.key=null;
        new Profile(restored).generate();
        ok(ProfileArchive.importProfiles(restored,full,pass)==3,"restore count");
        Profile r=new Profile(restored);
        ok(r.keepWG&&r.wgRoutes.equals(networks),"encrypted WG options");
        ok(!r.hotspot&&!r.localBridge,"restoring a backup must not grant hotspot access");
        ok(r.name().equals("家庭网络 (2)")&&r.secret().equals(secret)&&r.publicKey().equals(pub)&&r.mac().equals(mac),"encrypted identity");
        ok(Arrays.equals(r.v,home.v)
                &&r.wizard(restored).getAll().equals(home.wizard(ctx).getAll()),"settings, router and drafts");
        ok(wgCli.equals(RouterSettings.script(r,r.wizard(restored),WG_ONLY)),"restored WG creation mode");
        ok(vxCli.equals(RouterSettings.script(r,r.wizard(restored),VX_ONLY)),"restored VX details");
        ok(ProfileArchive.importProfiles(restored,plain,null)==3,"template count");
        Profile imported=new Profile(restored);
        ok(imported.keepWG&&imported.wgRoutes.equals(networks),"JSON WG options");
        ok(!imported.publicKey().equals(pub)&&!imported.mac().equals(mac)&&imported.name().equals("家庭网络 (3)"),"template isolation");
        ok(wgCli.replace(pub,imported.publicKey()).equals(RouterSettings.script(imported,imported.wizard(restored),WG_ONLY)),"template CLI must use the new key");
        ok(vxCli.equals(RouterSettings.script(imported,imported.wizard(restored),VX_ONLY)),"template VX details");
        ok(new Profile(restored,r.id).publicKey().equals(pub),"overwrote profile");
        JSONObject prior=new JSONObject(json);
        JSONArray oldItems=prior.getJSONArray("profiles");
        JSONObject wgOld=oldItems.getJSONObject(0).getJSONObject("wireguard");
        wgOld.put("routes","10.1.0.0/16\nSTOP");
        reject(restored,prior.toString().getBytes(StandardCharsets.UTF_8),null);
        wgOld.remove("keepOnline");wgOld.remove("routes");
        oldItems.getJSONObject(0).put("routing",new JSONObject().put("routeMode","white").put("customDns","192.0.2.1"));
        oldItems.getJSONObject(1).getJSONObject("vxlan").put("discovery",true);
        Context oldCtx=new Context();new Profile(oldCtx).generate();
        ok(ProfileArchive.importProfiles(oldCtx,prior.toString().getBytes(StandardCharsets.UTF_8),null)==3,"old profiles");
        ok(!new Profile(oldCtx).keepWG&&new Profile(oldCtx).wgRoutes.isEmpty(),"legacy WG defaults");
        ok(findByName(oldCtx,"工作室").v[5].equals("7788"),"old tunnel data");
        ok(!new String(ProfileArchive.exportProfiles(oldCtx,null),StandardCharsets.UTF_8).contains("192.0.2.1"),"obsolete fields discarded");
        String fullJson=new String(BackupCodec.decrypt(full,pass),StandardCharsets.UTF_8);
        JSONObject legacyFullObj=new JSONObject(fullJson);
        JSONArray legacyFullProfiles=legacyFullObj.getJSONArray("profiles");
        for(int i=0;i<legacyFullProfiles.length();i++){
            JSONObject item=legacyFullProfiles.getJSONObject(i);
            item.put("routing",new JSONObject().put("routeMode","global"));
            item.getJSONObject("vxlan").put("discovery",i==0);
        }
        byte[] legacyFullBytes=BackupCodec.encrypt(legacyFullObj.toString().getBytes(StandardCharsets.UTF_8),pass);
        Context legacyFullCtx=new Context();
        new Profile(legacyFullCtx).generate();
        ok(ProfileArchive.importProfiles(legacyFullCtx,legacyFullBytes,pass)==3,"legacy full import count");
        Profile legacyFullHome=new Profile(legacyFullCtx);
        ok(legacyFullHome.secret().equals(secret)&&legacyFullHome.mac().equals(mac),"legacy full identity");
        JSONObject bad=new JSONObject(json);
        bad.getJSONArray("profiles").getJSONObject(2).getJSONObject("vxlan").put("port","-1");
        reject(restored,bad.toString().getBytes(StandardCharsets.UTF_8),null);
        reject(restored,full,"bad password".toCharArray());
        reject(restored,Arrays.copyOf(full,7),null);
        reject(restored,new byte[ProfileArchive.MAX_BYTES+1],null);
        reject(restored,(json+"{}").getBytes(StandardCharsets.UTF_8),null);
        bad=new JSONObject(fullJson);
        bad.getJSONArray("profiles").getJSONObject(2).getJSONObject("identity").put("mac","bad mac");
        reject(restored,BackupCodec.encrypt(bad.toString().getBytes(StandardCharsets.UTF_8),pass),pass);
        // The import appends to the default profile. Its next export must still be restorable.
        Context many=new Context();
        new Profile(many).ensureIdentity();
        JSONObject batch=new JSONObject(json);
        JSONArray rows=new JSONArray();
        for(int i=0;i<256;i++)rows.put(new JSONObject(batch.getJSONArray("profiles")
                .getJSONObject(0).toString()).put("name","测试 "+i));
        batch.put("profiles",rows).put("selected",255);
        ok(ProfileArchive.importProfiles(many,batch.toString().getBytes(StandardCharsets.UTF_8),null)==256,"256 profiles");
        for(char[] password:new char[][]{null,pass}){
            Context target=new Context();
            byte[] archive=ProfileArchive.exportProfiles(many,password);
            ok(ProfileArchive.importProfiles(target,archive,password)==257,"257 profiles round trip");
            ok(new Profile(target).name().equals("测试 255"),"large backup selection");
        }
        Arrays.fill(pass,'\0');
        System.out.println("ProfileArchiveTest passed");
    }
}
