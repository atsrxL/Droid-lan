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
    private static boolean sameRouting(Profile p,String mode,boolean allLan,boolean mdns,boolean ssdp,boolean broadcast,boolean multicast){
        return mode.equals(p.routeMode)&&p.allLan==allLan&&p.mdns==mdns&&p.ssdp==ssdp
                &&p.broadcast==broadcast&&p.multicast==multicast;
    }
    private static Profile findByName(Context ctx,String name){
        for(String id:Profile.ids(ctx)){
            Profile p=new Profile(ctx,id);
            if(p.name().equals(name))return p;
        }
        throw new AssertionError("missing profile: "+name);
    }
    private static void rejectBadMode(Profile p,String badMode){
        String prev=p.routeMode;
        p.routeMode=badMode;
        ok(!p.valid(),"accepted invalid mode in valid(): "+badMode);
        try{
            p.args("198.51.100.1");
            throw new AssertionError("args accepted invalid mode: "+badMode);
        }catch(IllegalArgumentException expected){}
        try{
            p.save();
            throw new AssertionError("save accepted invalid mode: "+badMode);
        }catch(IllegalArgumentException expected){}
        p.routeMode=prev;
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
        ok(home.dnsMode.equals("follow")&&home.customDns.isEmpty(),"old profile follows mode");
        for(String ip:new String[]{"","invalid","one.example","127.0.0.1","0.0.0.0","::","::1","ff02::1","1.1.1.1 53","1.1.1.1\n","::ffff:192.0.2.1","2001:db8::1%eth0"})
            ok(!Profile.dnsAddress(ip,false),"invalid DNS accepted "+ip);
        ok(Profile.dnsAddress("198.18.0.2",true)&&Profile.dnsAddress("2001:db8::a",false)&&!Profile.dnsAddress("2001:db8::a",true),"custom DNS family");
        ok(home.id.equals("home")&&home.v[5].equals("1122"),"legacy migration");
        ok(sameRouting(home,"home",false,true,true,false,false),"legacy discovery=true migration");
        Context legacyOff=new Context();
        legacyOff.getSharedPreferences("home",0).edit().putBoolean("discovery",false).commit();
        ok(sameRouting(new Profile(legacyOff),"home",false,false,false,false,false),"legacy discovery=false migration");
        Context partialLegacy=new Context();
        partialLegacy.getSharedPreferences("home",0).edit().putBoolean("discovery",true).putBoolean("mdns",false).commit();
        ok(sameRouting(new Profile(partialLegacy),"home",false,false,true,false,false),"partial legacy migration");
        ok(sameRouting(new Profile(new Context()),"home",false,false,false,false,false),"fresh defaults");
        home.ensureIdentity();
        String pub=home.publicKey(),mac=home.mac(),secret=home.secret();
        home.ensureIdentity();
        ok(home.publicKey().equals(pub),"legacy identity");
        home.v[1]=Profile.b64(new byte[]{1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,29,30,31,32});
        ok(home.args("198.51.100.1").equals(home.v[3]+" "+home.v[4]+" 198.51.100.1 "+home.v[2]+" "+home.v[1]+" "
                +home.v[5]+" "+home.v[6]+" "+home.v[7]+" "+mac+" home 0 1 1 0 0"),"legacy args");
        home.routeMode="white";home.allLan=true;home.mdns=true;home.ssdp=false;home.broadcast=true;home.multicast=false;
        home.save();
        Profile reloaded=new Profile(ctx);
        ok(sameRouting(reloaded,"white",true,true,false,true,false),"saved routing fields");
        ok(!reloaded.prefs.getAll().containsKey("discovery"),"stale legacy discovery not cleared");
        ok(reloaded.valid(),"valid profile with white mode");
        ok(reloaded.args("198.51.100.1").equals(home.v[3]+" "+home.v[4]+" 198.51.100.1 "+home.v[2]+" "+home.v[1]+" "
                +home.v[5]+" "+home.v[6]+" "+home.v[7]+" "+mac+" white 1 1 0 1 0"),"args white");
        for(String mode:new String[]{"home","white","black","global"}){
            reloaded.routeMode=mode;
            ok(reloaded.valid(),"valid mode: "+mode);
            ok(reloaded.args("198.51.100.1").endsWith(" "+mac+" "+mode+" 1 1 0 1 0"),"args mode: "+mode);
        }
        reloaded.routeMode="white";
        for(String badMode:new String[]{null,"","HOME"," white","custom","home 1","home;id","home\n"}){
            rejectBadMode(reloaded,badMode);
        }
        ok(new Profile(ctx).routeMode.equals("white"),"failed save mutated prefs");
        Context corrupt=new Context();
        corrupt.getSharedPreferences("home",0).edit().putString("routeMode","bad-mode").commit();
        Profile badSaved=new Profile(corrupt);
        ok(!badSaved.valid(),"corrupt pref valid");
        try{
            badSaved.args("198.51.100.1");
            throw new AssertionError("corrupt pref args accepted");
        }catch(IllegalArgumentException expected){}
        try{
            ProfileArchive.exportProfiles(corrupt,null);
            throw new AssertionError("exported corrupt routeMode");
        }catch(IllegalStateException expected){}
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
        ok(sameRouting(work,"home",false,false,false,false,false),"fresh profile routing defaults");
        work.v[5]="7788";work.routeMode="black";work.ssdp=true;work.multicast=true;work.save();
        ok(work.args("198.51.100.2").endsWith(" "+work.mac()+" black 0 0 1 0 1"),"work args");
        ok(!home.hotspot&&!work.hotspot,"hotspot defaults off");
        home.hotspot=true;home.save();
        ok(!new Profile(ctx,home.id).localBridge,"legacy hotspot uses shared mode");
        home.localBridge=true;
        home.dnsMode="custom";home.customDns="198.18.0.2";home.customViaHome=true;home.save();
        work.dnsMode="smart";work.save();
        ProfileArchive.create(ctx,"第二个 VNI",home);
        Profile copy=new Profile(ctx);
        ok(!copy.hotspot&&!copy.localBridge&&new Profile(ctx,home.id).localBridge,"hotspot permission is profile-local");
        ok(copy.sameDns(home)&&copy.customViaHome&&copy.customDns.equals(home.customDns),"copied DNS");
        ok(copy.secret().equals(secret)&&copy.mac().equals(mac),"duplicate identity");
        ok(sameRouting(copy,"white",true,true,false,true,false),"copied routing settings");
        ok(copy.wizard(ctx).getString("saved8","").equals("WG.20.1")&&!copy.wizard(ctx).getBoolean("rules",true),"copied router parameters");
        ok(copy.wizard(ctx).getString("vx.draft9",null)==null,"copied draft");
        ok(vxCli.equals(RouterSettings.script(copy,copy.wizard(ctx),VX_ONLY)),"copied CLI");
        RouterConfig combined=new RouterConfig();
        combined.v=copy.v.clone();combined.clientKey=copy.publicKey();
        combined.existing=true;
        RouterSettings.save(copy.wizard(ctx),combined,BOTH,copy);
        ok(combined.script(VX_ONLY).equals(RouterSettings.script(copy,copy.wizard(ctx),VX_ONLY)),"stale VX overrides");
        copy.v[5]="345";copy.routeMode="global";copy.allLan=false;copy.mdns=false;copy.broadcast=false;copy.multicast=true;copy.save();
        Profile.publish(ctx,Profile.ids(ctx),home.id);
        Profile activeHome=new Profile(ctx);
        ok(activeHome.v[5].equals("1122")&&sameRouting(activeHome,"white",true,true,false,true,false),"cross-profile write");
        ok(sameRouting(new Profile(ctx,work.id),"black",false,false,true,false,true),"work profile isolation");
        ok(sameRouting(new Profile(ctx,copy.id),"global",false,false,false,false,true),"copy profile isolation");
        Profile brokenCopy=new Profile(ctx);
        brokenCopy.routeMode="evil";
        try{
            ProfileArchive.create(ctx,"非法复制",brokenCopy);
            throw new AssertionError("copied invalid routeMode");
        }catch(IllegalArgumentException expected){}
        ok(Profile.ids(ctx).size()==3&&Profile.selected(ctx).equals(home.id),"failed copy changed index");
        byte[] plain=ProfileArchive.exportProfiles(ctx,null);
        String json=new String(plain,StandardCharsets.UTF_8);
        ok(!json.contains(secret)&&!json.contains(mac)&&!json.contains("draft-test")&&!json.contains("privateKey"),"unsafe template");
        ok(json.contains("WG.20.1")&&json.contains("工作室")&&json.contains("\"routing\"")&&json.contains("\"routeMode\""),"missing saved values");
        char[] pass="a strong passphrase 备份".toCharArray();
        byte[] full=ProfileArchive.exportProfiles(ctx,pass);
        ok(!new String(full,StandardCharsets.ISO_8859_1).contains(secret),"private key visible");
        Context restored=new Context();
        DeviceKey.key=null;
        new Profile(restored).generate();
        ok(ProfileArchive.importProfiles(restored,full,pass)==3,"restore count");
        Profile r=new Profile(restored);
        ok(!r.hotspot&&!r.localBridge,"restoring a backup must not grant hotspot access");
        ok(r.sameDns(home)&&findByName(restored,"工作室").sameDns(work),"backup DNS strategies");
        ok(r.name().equals("家庭网络 (2)")&&r.secret().equals(secret)&&r.publicKey().equals(pub)&&r.mac().equals(mac),"encrypted identity");
        ok(sameRouting(r,"white",true,true,false,true,false)&&Arrays.equals(r.v,home.v)
                &&r.wizard(restored).getAll().equals(home.wizard(ctx).getAll()),"settings, routing, router and drafts");
        ok(sameRouting(findByName(restored,"工作室"),"black",false,false,true,false,true),"restored work routing");
        ok(sameRouting(findByName(restored,"第二个 VNI"),"global",false,false,false,false,true),"restored copy routing");
        ok(wgCli.equals(RouterSettings.script(r,r.wizard(restored),WG_ONLY)),"restored WG creation mode");
        ok(vxCli.equals(RouterSettings.script(r,r.wizard(restored),VX_ONLY)),"restored VX details");
        ok(ProfileArchive.importProfiles(restored,plain,null)==3,"template count");
        Profile imported=new Profile(restored);
        ok(imported.sameDns(home)&&findByName(restored,"工作室 (2)").sameDns(work),"template DNS strategies");
        ok(!imported.publicKey().equals(pub)&&!imported.mac().equals(mac)&&imported.name().equals("家庭网络 (3)"),"template isolation");
        ok(sameRouting(imported,"white",true,true,false,true,false),"template home routing");
        ok(sameRouting(findByName(restored,"工作室 (2)"),"black",false,false,true,false,true),"template work routing");
        ok(sameRouting(findByName(restored,"第二个 VNI (2)"),"global",false,false,false,false,true),"template copy routing");
        ok(wgCli.replace(pub,imported.publicKey()).equals(RouterSettings.script(imported,imported.wizard(restored),WG_ONLY)),"template CLI must use the new key");
        ok(vxCli.equals(RouterSettings.script(imported,imported.wizard(restored),VX_ONLY)),"template VX details");
        ok(new Profile(restored,r.id).publicKey().equals(pub),"overwrote profile");
        JSONObject prior=new JSONObject(json);
        JSONArray oldItems=prior.getJSONArray("profiles");
        for(int i=0;i<oldItems.length();i++){
            JSONObject old=oldItems.getJSONObject(i).getJSONObject("routing");
            old.remove("dnsMode");old.remove("customDns");old.remove("customViaHome");
            if(i==1)old.put("smartDns",true);
        }
        Context oldCtx=new Context();new Profile(oldCtx).generate();
        ProfileArchive.importProfiles(oldCtx,prior.toString().getBytes(StandardCharsets.UTF_8),null);
        ok(new Profile(oldCtx).dnsMode.equals("follow")&&findByName(oldCtx,"工作室").dnsMode.equals("smart"),"previous routing schema");
        JSONObject legacyPlainObj=new JSONObject(json);
        JSONArray legacyPlainProfiles=legacyPlainObj.getJSONArray("profiles");
        for(int i=0;i<legacyPlainProfiles.length();i++){
            JSONObject item=legacyPlainProfiles.getJSONObject(i);
            item.remove("routing");
            item.getJSONObject("vxlan").put("discovery",i!=1);
        }
        Context legacyPlainCtx=new Context();
        new Profile(legacyPlainCtx).generate();
        ok(ProfileArchive.importProfiles(legacyPlainCtx,legacyPlainObj.toString().getBytes(StandardCharsets.UTF_8),null)==3,"legacy plain import count");
        Profile legacyHome=new Profile(legacyPlainCtx);
        ok(sameRouting(legacyHome,"home",false,true,true,false,false),"legacy plain discovery=true");
        ok(sameRouting(findByName(legacyPlainCtx,"工作室"),"home",false,false,false,false,false),"legacy plain discovery=false");
        ok(sameRouting(findByName(legacyPlainCtx,"第二个 VNI"),"home",false,true,true,false,false),"legacy plain copy discovery=true");
        String fullJson=new String(BackupCodec.decrypt(full,pass),StandardCharsets.UTF_8);
        JSONObject legacyFullObj=new JSONObject(fullJson);
        JSONArray legacyFullProfiles=legacyFullObj.getJSONArray("profiles");
        for(int i=0;i<legacyFullProfiles.length();i++){
            JSONObject item=legacyFullProfiles.getJSONObject(i);
            item.remove("routing");
            item.getJSONObject("vxlan").put("discovery",i==0);
        }
        byte[] legacyFullBytes=BackupCodec.encrypt(legacyFullObj.toString().getBytes(StandardCharsets.UTF_8),pass);
        Context legacyFullCtx=new Context();
        new Profile(legacyFullCtx).generate();
        ok(ProfileArchive.importProfiles(legacyFullCtx,legacyFullBytes,pass)==3,"legacy full import count");
        Profile legacyFullHome=new Profile(legacyFullCtx);
        ok(legacyFullHome.secret().equals(secret)&&legacyFullHome.mac().equals(mac),"legacy full identity");
        ok(sameRouting(legacyFullHome,"home",false,true,true,false,false),"legacy full discovery=true");
        ok(sameRouting(findByName(legacyFullCtx,"工作室"),"home",false,false,false,false,false),"legacy full discovery=false");
        JSONObject bad=new JSONObject(json);
        bad.getJSONArray("profiles").getJSONObject(2).getJSONObject("vxlan").put("port","-1");
        reject(restored,bad.toString().getBytes(StandardCharsets.UTF_8),null);
        for(Object badMode:new Object[]{"evil","","HOME","home;id","home 1","home\n",123,true,JSONObject.NULL}){
            bad=new JSONObject(json);
            bad.getJSONArray("profiles").getJSONObject(0).getJSONObject("routing").put("routeMode",badMode);
            reject(restored,bad.toString().getBytes(StandardCharsets.UTF_8),null);
        }
        for(Object wrong:new Object[]{"automatic",false,"LOCAL",1,"follow\n","custom-home",JSONObject.NULL}){
            bad=new JSONObject(json);
            bad.getJSONArray("profiles").getJSONObject(0).getJSONObject("routing").put("dnsMode",wrong);
            reject(restored,bad.toString().getBytes(StandardCharsets.UTF_8),null);
        }
        for(String invalid:new String[]{"", "wlan0", "192.168.1.3\n", "2001:db8::1", "169.254.1.1", "1.1.1.1;id"}){
            bad=new JSONObject(json);
            bad.getJSONArray("profiles").getJSONObject(0).getJSONObject("routing").put("customDns",invalid);
            reject(restored,bad.toString().getBytes(StandardCharsets.UTF_8),null);
        }
        for(String flag:new String[]{"allLan","mdns","ssdp","broadcast","multicast","customViaHome"}){
            for(Object wrong:new Object[]{"true",1,0,JSONObject.NULL,new JSONArray()}){
                bad=new JSONObject(json);
                bad.getJSONArray("profiles").getJSONObject(0).getJSONObject("routing").put(flag,wrong);
                reject(restored,bad.toString().getBytes(StandardCharsets.UTF_8),null);
            }
            bad=new JSONObject(json);
            bad.getJSONArray("profiles").getJSONObject(0).getJSONObject("routing").remove(flag);
            reject(restored,bad.toString().getBytes(StandardCharsets.UTF_8),null);
        }
        bad=new JSONObject(json);
        bad.getJSONArray("profiles").getJSONObject(0).getJSONObject("routing").remove("routeMode");
        reject(restored,bad.toString().getBytes(StandardCharsets.UTF_8),null);
        bad=new JSONObject(json);
        bad.getJSONArray("profiles").getJSONObject(0).getJSONObject("routing").put("extra",true);
        reject(restored,bad.toString().getBytes(StandardCharsets.UTF_8),null);
        for(Object wrongRouting:new Object[]{"home",1,true,JSONObject.NULL,new JSONArray()}){
            bad=new JSONObject(json);
            bad.getJSONArray("profiles").getJSONObject(0).put("routing",wrongRouting);
            reject(restored,bad.toString().getBytes(StandardCharsets.UTF_8),null);
        }
        bad=new JSONObject(json);
        bad.getJSONArray("profiles").getJSONObject(0).remove("routing");
        reject(restored,bad.toString().getBytes(StandardCharsets.UTF_8),null);
        for(Object wrongDiscovery:new Object[]{"true",1,JSONObject.NULL}){
            bad=new JSONObject(json);
            JSONObject item=bad.getJSONArray("profiles").getJSONObject(0);
            item.remove("routing");
            item.getJSONObject("vxlan").put("discovery",wrongDiscovery);
            reject(restored,bad.toString().getBytes(StandardCharsets.UTF_8),null);
            bad=new JSONObject(json);
            bad.getJSONArray("profiles").getJSONObject(0).getJSONObject("vxlan").put("discovery",wrongDiscovery);
            reject(restored,bad.toString().getBytes(StandardCharsets.UTF_8),null);
        }
        reject(restored,full,"bad password".toCharArray());
        reject(restored,Arrays.copyOf(full,7),null);
        reject(restored,new byte[ProfileArchive.MAX_BYTES+1],null);
        reject(restored,(json+"{}").getBytes(StandardCharsets.UTF_8),null);
        bad=new JSONObject(fullJson);
        bad.getJSONArray("profiles").getJSONObject(2).getJSONObject("identity").put("mac","bad mac");
        reject(restored,BackupCodec.encrypt(bad.toString().getBytes(StandardCharsets.UTF_8),pass),pass);
        bad=new JSONObject(fullJson);
        bad.getJSONArray("profiles").getJSONObject(2).getJSONObject("routing").put("routeMode","home;rm -rf /");
        reject(restored,BackupCodec.encrypt(bad.toString().getBytes(StandardCharsets.UTF_8),pass),pass);
        bad=new JSONObject(fullJson);
        bad.getJSONArray("profiles").getJSONObject(2).getJSONObject("routing").put("multicast","1");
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
