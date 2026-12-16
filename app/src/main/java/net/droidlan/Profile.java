package net.droidlan;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Base64;
import java.net.*;
import java.security.*;
import java.security.spec.*;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Locale;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

final class Profile {
    static final String[] defaults={"","","51820","10.10.0.2","10.10.0.1","100","4789","1360"};
    static final String[] labels={"路由器地址","路由器公钥","WireGuard 端口","本机隧道 IP","路由器隧道 IP","VNI","VXLAN 端口","TAP MTU"};
    static final String ROUTE_HOME="home",ROUTE_WHITE="white",ROUTE_BLACK="black",ROUTE_GLOBAL="global";
    final String[] v=defaults.clone();
    String routeMode=ROUTE_HOME;
    boolean allLan,mdns,ssdp,broadcast,multicast;
    String dnsMode="follow",customDns="";
    boolean customViaHome;
    HomeNetwork home;
    boolean homeEnabled,resumeAway,hotspot,localBridge;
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
    static boolean validRouteMode(String mode){
        return ROUTE_HOME.equals(mode)||ROUTE_WHITE.equals(mode)||ROUTE_BLACK.equals(mode)||ROUTE_GLOBAL.equals(mode);
    }

    boolean sharedBridge(){return hotspot&&!localBridge;}
    void readBridge(){
        hotspot=prefs.getBoolean("hotspot",false);
        localBridge=hotspot&&prefs.getBoolean("localBridge",false);
    }
    boolean saveBridge(boolean enabled,boolean local){
        boolean old=prefs.getBoolean("hotspot",false),oldLocal=prefs.getBoolean("localBridge",false);
        boolean saved=prefs.edit().putBoolean("hotspot",enabled).putBoolean("localBridge",enabled&&local).commit();
        if(!saved)prefs.edit().putBoolean("hotspot",old).putBoolean("localBridge",oldLocal).commit();
        readBridge();
        return saved;
    }
    Profile(Context c){this(c,selected(c));}
    Profile(Context c,String key) {
        id=key;
        prefs=c.getSharedPreferences(key.equals(LEGACY)?LEGACY:"home-"+key,Context.MODE_PRIVATE);
        for(int i=0;i<v.length;i++) v[i]=prefs.getString("cfg"+i,v[i]);
        Map<String,?> all=prefs.getAll();
        routeMode=prefs.getString("routeMode",ROUTE_HOME);
        boolean hasMdns=all.containsKey("mdns"),hasSsdp=all.containsKey("ssdp");
        boolean legacy=(!hasMdns||!hasSsdp)&&prefs.getBoolean("discovery",false);
        dnsMode=prefs.getString("dnsMode",prefs.getBoolean("smartDns",false)?"smart":"follow");
        customDns=prefs.getString("customDns","");
        customViaHome=prefs.getBoolean("customViaHome",false);
        allLan=prefs.getBoolean("allLan",false);
        mdns=hasMdns?prefs.getBoolean("mdns",false):legacy;
        ssdp=hasSsdp?prefs.getBoolean("ssdp",false):legacy;
        broadcast=prefs.getBoolean("broadcast",false);
        multicast=prefs.getBoolean("multicast",false);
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
    static boolean dnsAddress(String ip,boolean viaHome){
        if(ip==null||ip.isEmpty()||ip.length()>45)return false;
        if(ipv4(ip))return !viaHome||!ip.startsWith("169.254.");
        // Only numeric IPv6 literals are permitted. Never resolve user-entered names.
        if(viaHome||!ip.contains(":")||!ip.matches("[a-fA-F0-9:]+"))return false;
        try{
            InetAddress v6=InetAddress.getByName(ip);
            return v6 instanceof Inet6Address&&!v6.isAnyLocalAddress()&&!v6.isLoopbackAddress()&&!v6.isMulticastAddress();
        }catch(UnknownHostException invalid){return false;}
    }
    boolean validDns(){
        if(!Arrays.asList("follow","smart","home","local","custom").contains(dnsMode)||customDns==null)return false;
        return customDns.isEmpty()?!"custom".equals(dnsMode):dnsAddress(customDns,customViaHome);
    }
    boolean usesLocalDns(){
        return !("home".equals(dnsMode)||"custom".equals(dnsMode)&&customViaHome||
                "follow".equals(dnsMode)&&ROUTE_GLOBAL.equals(routeMode));
    }
    void save(){
        if(!validRouteMode(routeMode)||!validDns())throw new IllegalArgumentException("routing");
        SharedPreferences.Editor e=prefs.edit()
                .putBoolean("hotspot",hotspot)
                .putBoolean("localBridge",hotspot&&localBridge)
                .putBoolean("homeEnabled",homeEnabled)
                .putBoolean("resumeAway",resumeAway)
                .remove("discovery")
                .putString("routeMode",routeMode)
                .remove("smartDns")
                .putString("dnsMode",dnsMode)
                .putString("customDns",customDns)
                .putBoolean("customViaHome",customViaHome)
                .putBoolean("allLan",allLan)
                .putBoolean("mdns",mdns)
                .putBoolean("ssdp",ssdp)
                .putBoolean("broadcast",broadcast)
                .putBoolean("multicast",multicast);
        if(home==null)e.remove("homeWifi");
        else try{e.putString("homeWifi",home.json().toString());}
        catch(org.json.JSONException ex){throw new IllegalStateException(ex);}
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
    boolean valid(){
        if(!validRouteMode(routeMode)||!validDns()) return false;
        for(int i=0;i<v.length;i++) if(error(i)!=null) return false;
        return true;
    }
    String endpoint() throws Exception {
        for(InetAddress a:InetAddress.getAllByName(v[0])) if(a instanceof Inet4Address && ipv4(a.getHostAddress())) {
            String host=a.getHostAddress();
            if(host.equals(v[4])||host.equals(v[3])) throw new UnknownHostException();
            return host;
        }
        throw new UnknownHostException();
    }
    private static String flag(boolean on){return on?"1":"0";}
    boolean sameDns(Profile p){
        return dnsMode.equals(p.dnsMode)&&(!"custom".equals(dnsMode)||
                customDns.equals(p.customDns)&&customViaHome==p.customViaHome);
    }
    boolean samePolicy(Profile p){return sameDns(p)&&routingArgs().equals(p.routingArgs());}
    String routingArgs(){
        if(!validRouteMode(routeMode))throw new IllegalArgumentException("routeMode");
        return routeMode+" "+flag(allLan)+" "+flag(mdns)+" "+flag(ssdp)+" "+flag(broadcast)+" "+flag(multicast);
    }
    String args(String host){
        return v[3]+" "+v[4]+" "+host+" "+v[2]+" "+v[1]+" "+v[5]+" "+v[6]+" "+v[7]+" "+mac()+" "+routingArgs();
    }
}
