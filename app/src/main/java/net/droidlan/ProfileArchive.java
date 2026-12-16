package net.droidlan;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** The on-disk profile index is published only after the entire import is staged. */
final class ProfileArchive {
    static final int MAX_BYTES=(1<<20)+53;
    private static final String[] NAMES={"endpoint","routerPublicKey","port","localIp","peerIp","vni","port","tapMtu"};
    private static final String TYPE="DroidLAN";
    private ProfileArchive(){}

    static boolean named(Context ctx,String name){
        for(String id:Profile.ids(ctx))if(new Profile(ctx,id).name().equalsIgnoreCase(name))return true;
        return false;
    }
    static synchronized void create(Context ctx,String name,Profile copy)throws Exception{
        if(!Profile.validName(name)||named(ctx,name))throw new IllegalArgumentException();
        if(copy!=null&&(!Profile.validRouteMode(copy.routeMode)||!copy.validDns()))throw new IllegalArgumentException();
        Profile p=Profile.fresh(ctx);
        try{
            p.name(name);
            if(copy==null)p.generate();
            else{
                System.arraycopy(copy.v,0,p.v,0,8);
                p.routeMode=copy.routeMode;
                p.dnsMode=copy.dnsMode;p.customDns=copy.customDns;p.customViaHome=copy.customViaHome;
                p.allLan=copy.allLan;
                p.mdns=copy.mdns;
                p.ssdp=copy.ssdp;
                p.broadcast=copy.broadcast;
                p.multicast=copy.multicast;
                p.home=copy.home;
                p.homeEnabled=copy.homeEnabled;
                p.resumeAway=copy.resumeAway;
                p.install(Profile.decode(copy.secret()),copy.mac(),copy.publicKey());
                applyWizard(p.wizard(ctx),wizard(copy.wizard(ctx),false),false);
            }
            p.save();
            List<String> ids=Profile.ids(ctx);ids.add(p.id);
            Profile.publish(ctx,ids,p.id);
        }catch(Exception e){p.erase(ctx);throw e;}
    }

    private static boolean saved(String k){
        return k.matches("((wg|vx)\\.)?rules")||k.matches("saved(8|9|1[0-4]|Existing)|vx\\.saved(3|4|8|11)");
    }
    private static JSONObject wizard(SharedPreferences prefs,boolean drafts)throws JSONException{
        JSONObject result=new JSONObject();
        for(Map.Entry<String,?> e:prefs.getAll().entrySet())
            if(saved(e.getKey())||drafts)result.put(e.getKey(),e.getValue());
        return result;
    }
    private static void applyWizard(SharedPreferences prefs,JSONObject obj,boolean drafts)throws Exception{
        SharedPreferences.Editor out=prefs.edit();
        Iterator<String> keys=obj.keys();
        while(keys.hasNext()){
            String k=keys.next();
            Object v=obj.get(k);
            if(!saved(k)&&(!drafts || !k.matches("((wg|vx)\\.)?(step|source|returned|existing|firewall|draft([0-9]|1[0-4]))")))
                throw new IllegalArgumentException();
            if(k.endsWith("rules")||k.endsWith("existing")||k.equals("savedExisting")||k.endsWith("firewall")){
                if(!(v instanceof Boolean))throw new IllegalArgumentException();
                out.putBoolean(k,(Boolean)v);
            }else if(k.endsWith("step")){
                if(!(v instanceof Integer)||(Integer)v<0||(Integer)v>3)throw new IllegalArgumentException();
                out.putInt(k,(Integer)v);
            }else{
                // Drafts may include an entire form. The archive byte limit also covers old drafts.
                if(!(v instanceof String))throw new IllegalArgumentException();
                out.putString(k,(String)v);
            }
        }
        if(!out.commit())throw new IllegalStateException();
    }
    static byte[] exportProfiles(Context ctx,char[] password)throws Exception{
        boolean full=password!=null;
        List<String> ids=Profile.ids(ctx);
        JSONArray list=new JSONArray();
        for(String id:ids){
            Profile p=new Profile(ctx,id);
            if(!Profile.validRouteMode(p.routeMode)||!p.validDns())throw new IllegalStateException();
            JSONObject wg=new JSONObject(), vx=new JSONObject(), routing=new JSONObject();
            for(int i=0;i<8;i++)(i<5?wg:vx).put(NAMES[i],p.v[i]);
            routing.put("routeMode",p.routeMode)
                    .put("dnsMode",p.dnsMode).put("customDns",p.customDns).put("customViaHome",p.customViaHome)
                    .put("allLan",p.allLan)
                    .put("mdns",p.mdns)
                    .put("ssdp",p.ssdp)
                    .put("broadcast",p.broadcast)
                    .put("multicast",p.multicast);
            JSONObject item=new JSONObject().put("name",p.name()).put("wireguard",wg)
                    .put("vxlan",vx).put("routing",routing).put("routerOS",wizard(p.wizard(ctx),full));
            if(full){
                if(p.home!=null)item.put("homeWifi",p.home.json().put("enabled",p.homeEnabled)
                        .put("resumeAway",p.resumeAway));
                if(!Profile.validKey(p.publicKey())||!Profile.validMac(p.mac()))throw new IllegalStateException();
                item.put("identity",new JSONObject().put("privateKey",p.secret()).put("publicKey",p.publicKey()).put("mac",p.mac()));
            }
            list.put(item);
        }
        JSONObject root=new JSONObject().put("format",TYPE).put("version",1).put("full",full)
                .put("selected",ids.indexOf(Profile.selected(ctx))).put("profiles",list);
        byte[] bytes=(full?root.toString():root.toString(2)).getBytes(StandardCharsets.UTF_8);
        if(bytes.length>(1<<20)){Arrays.fill(bytes,(byte)0);throw new IllegalArgumentException();}
        if(!full)return bytes;
        try{return BackupCodec.encrypt(bytes,password);}finally{Arrays.fill(bytes,(byte)0);}
    }
    private static String str(JSONObject obj,String key)throws JSONException{
        Object v=obj.get(key);
        if(!(v instanceof String)||((String)v).length()>255)throw new IllegalArgumentException();
        return (String)v;
    }
    private static boolean bool(JSONObject obj,String key)throws JSONException{
        Object v=obj.get(key);
        if(!(v instanceof Boolean))throw new IllegalArgumentException();
        return (Boolean)v;
    }
    private static void applyRouting(Profile p,JSONObject item,JSONObject vx)throws JSONException{
        boolean hasDiscovery=vx.has("discovery");
        boolean legacyDiscovery=hasDiscovery&&bool(vx,"discovery");
        if(item.has("routing")){
            Object raw=item.get("routing");
            if(!(raw instanceof JSONObject))throw new IllegalArgumentException();
            JSONObject routing=(JSONObject)raw;
            String mode=str(routing,"routeMode");
            if(!Profile.validRouteMode(mode))throw new IllegalArgumentException();
            p.routeMode=mode;
            p.allLan=bool(routing,"allLan");
            p.mdns=bool(routing,"mdns");
            p.ssdp=bool(routing,"ssdp");
            p.broadcast=bool(routing,"broadcast");
            p.multicast=bool(routing,"multicast");
            if(routing.has("dnsMode")){
                p.dnsMode=str(routing,"dnsMode");
                p.customDns=str(routing,"customDns");
                p.customViaHome=bool(routing,"customViaHome");
                if(routing.length()!=9||!p.validDns())throw new IllegalArgumentException();
            }else{
                p.dnsMode=routing.has("smartDns")&&bool(routing,"smartDns")?"smart":"follow";
                if(routing.length()!=(routing.has("smartDns")?7:6))throw new IllegalArgumentException();
            }
        }else{
            if(!hasDiscovery)throw new IllegalArgumentException();
            p.routeMode=Profile.ROUTE_HOME;
            p.allLan=false;
            p.mdns=legacyDiscovery;
            p.ssdp=legacyDiscovery;
            p.broadcast=false;
            p.multicast=false;
        }
    }
    private static String unique(Set<String> used,String name){
        if(!Profile.validName(name))throw new IllegalArgumentException();
        for(int n=1;;n++){
            String suffix=n==1?"":" ("+n+")";
            int end=Math.min(name.length(),40-suffix.length());
            if(end>0&&Character.isHighSurrogate(name.charAt(end-1)))end--;
            String choice=name.substring(0,end).trim()+suffix;
            if(used.add(choice))return choice;
        }
    }
    // Keep the parser's nesting bounded, including on malformed document-provider input.
    private static JSONObject parse(byte[] raw)throws Exception{
        String text=new String(raw,StandardCharsets.UTF_8);
        boolean escaped=false,quoted=false;int depth=0;
        for(int i=0;i<text.length();i++){
            char ch=text.charAt(i);
            if(escaped){escaped=false;continue;}
            if(quoted&&ch=='\\'){escaped=true;continue;}
            if(ch=='"'){quoted=!quoted;continue;}
            if(quoted)continue;
            if(ch=='/'||ch=='#'||ch=='\'')throw new IllegalArgumentException();
            if(ch=='{'||ch=='[')depth++;
            if(ch=='}'||ch==']')depth--;
            if(depth<0||depth>10)throw new IllegalArgumentException();
        }
        if(depth!=0||quoted)throw new IllegalArgumentException();
        JSONTokener t=new JSONTokener(text);
        Object value=t.nextValue();
        if(!(value instanceof JSONObject)||t.nextClean()!=0)throw new IllegalArgumentException();
        return (JSONObject)value;
    }
    static synchronized int importProfiles(Context ctx,byte[] data,char[] password)throws Exception{
        if(data.length==0||data.length>MAX_BYTES)throw new IllegalArgumentException();
        boolean full=BackupCodec.isEncrypted(data);
        if(full!=(password!=null))throw new IllegalArgumentException();
        byte[] raw=full?BackupCodec.decrypt(data,password):data;
        JSONObject root;
        try{root=parse(raw);}finally{if(full)Arrays.fill(raw,(byte)0);}
        if(!TYPE.equals(root.get("format"))||!Integer.valueOf(1).equals(root.get("version"))
                ||!Boolean.valueOf(full).equals(root.get("full")))throw new IllegalArgumentException();
        JSONArray items=root.getJSONArray("profiles");
        Object rawSelected=root.get("selected");
        if(!(rawSelected instanceof Integer))throw new IllegalArgumentException();
        int selected=(Integer)rawSelected;
        // Match the export's byte limit even after appending an earlier backup.
        if(selected<0||selected>=items.length())throw new IllegalArgumentException();
        List<String> ids=Profile.ids(ctx);
        Set<String> used=new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for(String id:ids)used.add(new Profile(ctx,id).name());
        ArrayList<Profile> staged=new ArrayList<>();
        try{
            for(int i=0;i<items.length();i++){
                JSONObject item=items.getJSONObject(i);
                JSONObject wg=item.getJSONObject("wireguard"),vx=item.getJSONObject("vxlan");
                Profile p=Profile.fresh(ctx);staged.add(p);
                p.name(unique(used,str(item,"name")));
                for(int k=0;k<8;k++)p.v[k]=str(k<5?wg:vx,NAMES[k]);
                applyRouting(p,item,vx);
                if(item.has("homeWifi")){
                    if(!full)throw new IllegalArgumentException("home Wi-Fi requires encrypted backup");
                    JSONObject wifi=item.getJSONObject("homeWifi");
                    p.home=HomeNetwork.from(wifi);
                    p.homeEnabled=bool(wifi,"enabled");
                    p.resumeAway=bool(wifi,"resumeAway");
                    if(!p.homeEnabled&&p.resumeAway)throw new IllegalArgumentException("resumeAway");
                    if(p.home==null)p.homeEnabled=p.resumeAway=false;
                }
                if(full){
                    JSONObject identity=item.getJSONObject("identity");
                    String key=str(identity,"privateKey"),pub=str(identity,"publicKey");
                    if(!Profile.validKey(key)||!Profile.validKey(pub))throw new IllegalArgumentException();
                    p.install(Profile.decode(key),str(identity,"mac"),pub);
                }else{
                    if(item.has("identity")||wg.has("privateKey"))throw new IllegalArgumentException();
                    p.generate();
                }
                // A just-created profile may still lack its server endpoint and public key.
                for(int k=0;k<8;k++)if(!(k<2&&p.v[k].isEmpty())&&p.error(k)!=null)
                    throw new IllegalArgumentException();
                applyWizard(p.wizard(ctx),item.getJSONObject("routerOS"),full);
                p.save();ids.add(p.id);
            }
            Profile.publish(ctx,ids,staged.get(selected).id);
            return staged.size();
        }catch(Exception ex){
            for(Profile p:staged)p.erase(ctx);
            throw ex;
        }
    }
}
