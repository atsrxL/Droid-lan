package net.droidlan;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Base64;
import java.security.*;
import java.security.spec.*;
import java.util.Arrays;
import java.util.List;
import android.content.pm.PackageManager;
import java.util.UUID;
import java.util.Locale;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

final class Profile {
    static final String[] defaults={"","","51820","10.10.0.2","10.10.0.1","100","4789","1360"};
    static final String[] labels={"路由器地址","路由器公钥","WireGuard 端口","本机隧道 IP","路由器隧道 IP","VNI","VXLAN 端口","TAP MTU"};
    final String[] v=defaults.clone();
    final boolean cellular;
    static boolean hasCellular(Context ctx){
        return ctx.getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEPHONY_DATA);
    }
    HomeNetwork home;
    boolean homeEnabled,resumeAway,hotspot,localBridge;
    boolean keepWG;
    String wgRoutes="";
    final SharedPreferences prefs;
    final String id;
    static final String LEGACY="home";
    private static final String INDEX="profiles.v1";
    static SharedPreferences index(Context c){return c.getSharedPreferences(INDEX,Context.MODE_PRIVATE);}
    static List<String> ids(Context c){
        return new java.util.ArrayList<>(Arrays.asList(index(c).getString("ordered",LEGACY).split(",")));
    }
    static String selected(Context c){return index(c).getString("active",LEGACY);}
    static void publish(Context c,List<String> ids,String active){
        if(ids.isEmpty()||!ids.contains(active))throw new IllegalArgumentException();
        SharedPreferences reg=index(c);
        String oldIds=reg.getString("ordered",LEGACY),oldActive=selected(c);
        if(!reg.edit().putString("ordered",String.join(",",ids)).putString("active",active).commit()){
            // commit() updates the in-memory preferences before attempting persistence.
            reg.edit().putString("ordered",oldIds).putString("active",oldActive).commit();
            throw new IllegalStateException("index");
        }
    }
    static Profile fresh(Context c){return new Profile(c,UUID.randomUUID().toString());}
    SharedPreferences wizard(Context c){
        return c.getSharedPreferences(id.equals(LEGACY)?"router-wizard":"router-wizard-"+id,Context.MODE_PRIVATE);
    }
    void erase(Context c){prefs.edit().clear().commit();wizard(c).edit().clear().commit();}
    String name(){return prefs.getString("name","家庭网络");}
    void name(String name){
        if(!prefs.edit().putString("name",name).commit())throw new IllegalStateException("profile");
    }
    static boolean validName(String name){
        return name!=null && !name.trim().isEmpty() && name.length()<=40 &&
                !java.util.regex.Pattern.compile("[\\p{Cc}\\p{Cf}]").matcher(name).find();
    }
    boolean sharedBridge(){return hotspot&&!localBridge;}
    void readBridge(){
        hotspot=cellular&&prefs.getBoolean("hotspot",false);
        localBridge=hotspot&&prefs.getBoolean("localBridge",false);
    }
    boolean saveBridge(boolean enabled,boolean local){
        if(enabled&&!cellular)return false;
        boolean old=prefs.getBoolean("hotspot",false),oldLocal=prefs.getBoolean("localBridge",false);
        boolean saved=prefs.edit().putBoolean("hotspot",enabled).putBoolean("localBridge",enabled&&local).commit();
        if(!saved)prefs.edit().putBoolean("hotspot",old).putBoolean("localBridge",oldLocal).commit();
        readBridge();
        return saved;
    }
    Profile(Context c){this(c,selected(c));}
    Profile(Context c,String key) {
        id=key;
        cellular=hasCellular(c);
        prefs=c.getSharedPreferences(key.equals(LEGACY)?LEGACY:"home-"+key,Context.MODE_PRIVATE);
        for(int i=0;i<v.length;i++) v[i]=prefs.getString("cfg"+i,v[i]);
        keepWG=prefs.getBoolean("keepWG",false);
        wgRoutes=prefs.getString("wgRoutes","");
        String saved=prefs.getString("homeWifi","");
        if(!saved.isEmpty()){
            try{
                org.json.JSONObject wifi=new org.json.JSONObject(saved);
                home=HomeNetwork.from(wifi);
                if(home==null)prefs.edit().remove("homeWifi").remove("homeEnabled").remove("resumeAway").apply();
                else if(wifi.length()>2)prefs.edit().putString("homeWifi",home.json().toString()).apply();
            }
            catch(org.json.JSONException|IllegalArgumentException invalid){home=null;}
        }
        // Bridge consent is device-local. Never opt in via a backup or profile copy.
        readBridge();
        homeEnabled=home!=null&&prefs.getBoolean("homeEnabled",false);
        resumeAway=homeEnabled&&prefs.getBoolean("resumeAway",false);
    }
    void save(){
        SharedPreferences.Editor e=prefs.edit()
                .putBoolean("keepWG",keepWG)
                .putString("wgRoutes",routes(wgRoutes))
                .putBoolean("hotspot",hotspot)
                .putBoolean("localBridge",hotspot&&localBridge)
                .putBoolean("homeEnabled",homeEnabled)
                .putBoolean("resumeAway",resumeAway);
        if(home==null)e.remove("homeWifi");
        else try{e.putString("homeWifi",home.json().toString());}
        catch(org.json.JSONException ex){throw new IllegalStateException(ex);}
        if(!v[0].equalsIgnoreCase(prefs.getString("cfg0","")))e.remove("lastEndpointHost").remove("lastEndpointIp");
        for(int i=0;i<v.length;i++) e.putString("cfg"+i,v[i]);
        if(!e.commit())throw new IllegalStateException("save");
    }
    static String b64(byte[] bytes){return Base64.getEncoder().encodeToString(bytes);}
    static byte[] decode(String s){return Base64.getDecoder().decode(s);}
    String publicKey(){ return prefs.getString("public",""); }
    String mac(){ return prefs.getString("mac",""); }
    private static final Object GENERATION_LOCK=new Object();
    void ensureIdentity() throws Exception {
        synchronized(GENERATION_LOCK){if(publicKey().isEmpty())generate();}
    }
    synchronized void generate() throws Exception {
        SecureRandom rand=new SecureRandom();
        byte[] bytes=new byte[32];
        rand.nextBytes(bytes);
        bytes[0]&=248; bytes[31]&=127; bytes[31]|=64;
        String mac=mac();
        if(mac.isEmpty())mac=String.format(Locale.US,"02:%02x:%02x:%02x:%02x:%02x",
                rand.nextInt(256),rand.nextInt(256),rand.nextInt(256),rand.nextInt(256),rand.nextInt(256));
        install(bytes,mac,null);
    }
    static boolean validMac(String mac){
        return mac!=null && mac.matches("(?i)[0-9a-f][26ae](:[0-9a-f]{2}){5}");
    }
    void install(byte[] bytes,String mac,String expected) throws Exception {
        try {
            if(bytes.length!=32 || !validMac(mac))throw new IllegalArgumentException("identity");
            KeyFactory f=KeyFactory.getInstance("XDH");
            // RFC 8410 PKCS#8 private key and the standard X25519 base point.
            byte[] pk=Arrays.copyOf(decode("MC4CAQAwBQYDK2VuBCIEIA=="),48);
            System.arraycopy(bytes,0,pk,16,32);
            byte[] point=Arrays.copyOf(decode("MCowBQYDK2VuAyEA"),44);
            point[12]=9;
            KeyAgreement agree=KeyAgreement.getInstance("XDH");
            agree.init(f.generatePrivate(new PKCS8EncodedKeySpec(pk)));
            Arrays.fill(pk,(byte)0);
            agree.doPhase(f.generatePublic(new X509EncodedKeySpec(point)),true);
            String pub=b64(agree.generateSecret());
            if(expected!=null&&!expected.equals(pub))throw new IllegalArgumentException("identity mismatch");
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,DeviceKey.aes());
            if(!prefs.edit().putString("public",pub).putString("iv",b64(cipher.getIV()))
                    .putString("enc",b64(cipher.doFinal(bytes))).putString("mac",mac).commit())
                throw new IllegalStateException();
        } finally { Arrays.fill(bytes,(byte)0); }
    }
    String secret() throws Exception {
        Cipher c=Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE,DeviceKey.aes(),new GCMParameterSpec(128,decode(prefs.getString("iv",""))));
        byte[] key=c.doFinal(decode(prefs.getString("enc","")));
        try { return b64(key); } finally { Arrays.fill(key,(byte)0); }
    }
    static boolean ipv4(String s) {
        String[] a=s.split("\\.",-1);
        if(a.length!=4) return false;
        for(String p:a) if(!p.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(p)>255) return false;
        int first=Integer.parseInt(a[0]);
        return first!=0 && first!=127 && first<224;
    }
    static boolean validKey(String s){
        if(!s.matches("[A-Za-z0-9+/]{43}=")) return false;
        byte[] b=decode(s);
        return b.length==32 && !Arrays.equals(b,new byte[32]) && b64(b).equals(s);
    }
    String error(int i){
        String s=v[i];
        if(i==0){
            if(s.isEmpty()) return "填写路由器公网 IP 或域名";
            if(s.matches("[0-9.]+")) return ipv4(s)?null:"请输入有效的 IPv4";
            return s.length()<=253 && s.matches("(?i)[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*")?null:"请只填写域名，不含协议和端口";
        }
        if(i==1) return validKey(s)&&!s.equals(publicKey())?null:"需要路由器的 44 位 WireGuard 公钥";
        if(i==3||i==4){
            if(!ipv4(s)) return "请输入 IPv4 地址，不带掩码";
            return i==4&&s.equals(v[3])?"两端隧道地址必须不同":null;
        }
        int min=i==7?576:1, max=i==7?1370:i==5?16777215:65535;
        if(s.matches("[1-9][0-9]{0,7}") && Integer.parseInt(s)>=min && Integer.parseInt(s)<=max) return null;
        return "取值范围 "+min+" – "+max;
    }
    boolean validWG(){
        for(int i=0;i<5;i++)if(error(i)!=null)return false;
        return true;
    }
    boolean valid(){
        if(!validWG())return false;
        for(int i=5;i<v.length;i++)if(error(i)!=null)return false;
        return true;
    }
    boolean usableEndpoint(String ip,String network){
        return ipv4(ip)&&!ip.equals(v[3])&&!ip.equals(v[4])&&!contains(network,ip);
    }
    String cachedEndpoint(String network){
        if(ipv4(v[0])||!v[0].equalsIgnoreCase(prefs.getString("lastEndpointHost","")))return "";
        String ip=prefs.getString("lastEndpointIp","");
        return usableEndpoint(ip,network)?ip:"";
    }
    void rememberEndpoint(String ip){
        if(ipv4(v[0])||!ipv4(ip)||!v[0].equalsIgnoreCase(prefs.getString("cfg0","")))return;
        prefs.edit().putString("lastEndpointHost",v[0]).putString("lastEndpointIp",ip).apply();
    }
    void forgetEndpoint(String ip){
        if(v[0].equalsIgnoreCase(prefs.getString("lastEndpointHost",""))&&ip.equals(prefs.getString("lastEndpointIp","")))
            prefs.edit().remove("lastEndpointHost").remove("lastEndpointIp").apply();
    }
    private static int ip4(String value){
        int n=0;
        for(String part:value.split("\\."))n=(n<<8)|Integer.parseInt(part);
        return n;
    }
    static String network(Profile p,Context ctx){
        String peer=p.v[4],local=p.v[3],bits=p.wizard(ctx).getString("saved11","");
        if(!Profile.ipv4(peer)||!Profile.ipv4(local))return "等待配置";
        if(!bits.matches("[1-9]|[12][0-9]|30"))return peer+"/32";
        int mask=-1<<(32-Integer.parseInt(bits)),base=ip4(peer)&mask;
        if(base!=(ip4(local)&mask))return peer+"/32";
        return (base>>>24)+"."+(base>>>16&255)+"."+(base>>>8&255)+"."+(base&255)+"/"+bits;
    }
    static boolean contains(String cidr,String address){
        String[] parts=cidr.split("/");
        int mask=-1<<(32-Integer.parseInt(parts[1]));
        return (ip4(parts[0])&mask)==(ip4(address)&mask);
    }
    // Only canonical, disjoint IPv4 destinations enter the root control pipe.
    static String routes(String text){
        if(text.trim().isEmpty())return "";
        String[] entries=text.split(",",-1);
        if(entries.length>64)throw new IllegalArgumentException("最多添加 64 个网段");
        for(int i=0;i<entries.length;i++){
            String[] parts=entries[i].trim().split("/",-1);
            if(parts.length>2||!ipv4(parts[0])||parts.length==2&&!parts[1].matches("[1-9]|[12][0-9]|3[0-2]"))
                throw new IllegalArgumentException("填写 IPv4 地址或网段，例如 10.60.0.0/16");
            int bits=parts.length==1?32:Integer.parseInt(parts[1]);
            int base=ip4(parts[0])&(-1<<(32-bits));
            String network=(base>>>24)+"."+(base>>>16&255)+"."+(base>>>8&255)+"."+(base&255);
            String cidr=network+"/"+bits;
            if(!ipv4(network)||contains(cidr,"127.0.0.1")||contains(cidr,"224.0.0.0"))
                throw new IllegalArgumentException("网段不能覆盖保留地址或默认路由");
            if(!network.equals(parts[0]))throw new IllegalArgumentException("网段请填写 "+cidr);
            for(int j=0;j<i;j++)if(contains(entries[j],network)||contains(cidr,entries[j].split("/")[0]))
                throw new IllegalArgumentException("与 "+entries[j]+" 重复或重叠");
            entries[i]=cidr;
        }
        return String.join(",",entries);
    }
    boolean saveWGOptions(boolean keep,String routes){
        String list=routes(routes);
        if(!prefs.edit().putBoolean("keepWG",keep).putString("wgRoutes",list).commit()){
            prefs.edit().putBoolean("keepWG",keepWG).putString("wgRoutes",wgRoutes).commit();
            return false;
        }
        keepWG=keep;wgRoutes=list;
        return true;
    }
    String vxArgs(){
        if(!validMac(mac()))throw new IllegalStateException("Invalid TAP address");
        return v[5]+" "+v[6]+" "+v[7]+" "+mac();
    }
    String args(String host,boolean onlyWG){
        String wg=v[3]+" "+v[4]+" "+host+" "+v[2]+" "+v[1];
        return onlyWG?wg:wg+" "+vxArgs();
    }
}
