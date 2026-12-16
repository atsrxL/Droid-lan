package net.droidlan;

import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/** A user-confirmed Wi-Fi identity. The tablet's own DHCP address may change. */
final class HomeNetwork {
    enum State { OFF, CHECKING, HOME, AWAY, CONFLICT, UNKNOWN }
    final String ssid,network;
    private static final String NAME="Wifi is connected to ";
    private static final Pattern CONTROL=Pattern.compile("\\p{Cc}");

    HomeNetwork(String ssid,String network){
        this.ssid=ssid;this.network=network;
    }
    private static int ip(String address){
        int n=0;
        for(String part:address.split("\\."))n=(n<<8)|Integer.parseInt(part);
        return n;
    }
    static String prefix(String address,int bits){
        int n=ip(address)&(-1<<(32-bits));
        return (n>>>24)+"."+(n>>>16&255)+"."+(n>>>8&255)+"."+(n&255)+"/"+bits;
    }
    static boolean overlaps(String a,String b){
        if(a.isEmpty()||b.isEmpty())return false;
        String[] x=a.split("/"),y=b.split("/");
        int bits=Math.min(Integer.parseInt(x[1]),Integer.parseInt(y[1]));
        return ((ip(x[0])^ip(y[0]))&(-1<<(32-bits)))==0;
    }
    boolean valid(){
        if(ssid.isEmpty()||ssid.length()>128||ssid.equalsIgnoreCase("<unknown ssid>")||CONTROL.matcher(ssid).find())return false;
        String[] cidr=network.split("/",-1);
        if(cidr.length!=2||!cidr[1].matches("[89]|[12][0-9]|30")||!Profile.ipv4(cidr[0]))return false;
        int bits=Integer.parseInt(cidr[1]),n=ip(cidr[0]);
        boolean lan=(n>>>24==10&&bits>=8)||(n>>>20==0xac1&&bits>=12)||(n>>>16==0xc0a8&&bits>=16);
        return lan&&prefix(cidr[0],bits).equals(network);
    }
    boolean matches(HomeNetwork live){
        return live!=null&&ssid.equals(live.ssid)&&network.equals(live.network);
    }
    static HomeNetwork parse(String output,String network){
        String ssid=null;
        for(String line:output.split("\n")){
            if(!line.startsWith(NAME))continue;
            String name=line.substring(NAME.length());
            if(name.length()>=2&&name.startsWith("\"")&&name.endsWith("\""))
                name=name.substring(1,name.length()-1);
            // Multiple active WLANs with different names cannot be attributed to this subnet.
            if(ssid!=null&&!ssid.equals(name))return null;
            ssid=name;
        }
        if(ssid==null)return null;
        HomeNetwork result=new HomeNetwork(ssid,network);
        return result.valid()?result:null;
    }
    JSONObject json()throws JSONException{
        return new JSONObject().put("ssid",ssid).put("network",network);
    }
    static HomeNetwork from(JSONObject o)throws JSONException{
        HomeNetwork saved=new HomeNetwork(string(o,"ssid"),string(o,"network"));
        // Older profiles could be enrolled with only a BSSID. They need a new enrollment.
        if(saved.ssid.isEmpty()&&o.has("bssid"))return null;
        if(!saved.valid())throw new IllegalArgumentException("home Wi-Fi");
        return saved;
    }
    private static String string(JSONObject o,String key)throws JSONException{
        Object v=o.get(key);
        if(!(v instanceof String))throw new IllegalArgumentException(key);
        return (String)v;
    }
}
