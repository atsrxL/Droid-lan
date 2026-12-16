package net.droidlan;

import android.content.Context;
import java.nio.charset.StandardCharsets;
import org.json.*;
import static net.droidlan.HomeNetwork.State.*;
import static net.droidlan.HomePolicy.*;
import static net.droidlan.HomePolicy.Action.*;

public final class HomeNetworkTest {
    private static final String LAN="192.168.123.0/24";
    private static final String OUTPUT="Wifi is connected to \"家里 Wifi\"\n"+
            "WifiInfo: SSID: \"家里 Wifi\", BSSID: 40:00:AB:11:cd:55, MAC: 11:22:33:44:55:66, IP: /192.168.123.40\n"+
            "DL-GATEWAY 80:AB:cd:11:09:33\n";
    private static void check(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    public static void main(String[] args)throws Exception{
        HomeNetwork home=HomeNetwork.parse(OUTPUT,LAN);
        check(home!=null&&home.ssid.equals("家里 Wifi")&&home.network.equals(LAN),"Wi-Fi identity");
        check(HomeNetwork.prefix("192.168.123.90",24).equals(LAN),"mask");
        check(HomeNetwork.overlaps(LAN,"192.168.0.0/16")&&HomeNetwork.overlaps("192.168.123.128/25",LAN)
                &&!HomeNetwork.overlaps(LAN,"192.168.124.0/24"),"overlap");
        check(HomeNetwork.parse(OUTPUT.replace("家里 Wifi","<unknown ssid>"),LAN)==null,"no AP fallback");
        check(HomeNetwork.parse("Wifi is connected to \"\"",LAN)==null,"empty name");
        check(HomeNetwork.parse(OUTPUT+OUTPUT.replace("家里 Wifi","Guest"),LAN)==null,"ambiguous WLANs");
        check(home.matches(HomeNetwork.parse(OUTPUT+OUTPUT,LAN)),"duplicate name while roaming");
        check(!new HomeNetwork("a\nb",LAN).valid(),"multiline SSID");
        check(!home.matches(new HomeNetwork("家里 wifi",LAN)),"SSID case");
        check(!home.matches(new HomeNetwork("家里 Wifi ","192.168.123.0/24")),"SSID whitespace");
        check(!home.matches(new HomeNetwork(home.ssid,"192.168.123.0/25")),"exact prefix");
        for(String bad:new String[]{"192.168.123.1/24","8.0.0.0/8","10.1.0.0/7","172.16.0.0/11","invalid/24"})
            check(HomeNetwork.parse(OUTPUT,bad)==null,"invalid CIDR "+bad);
        HomeNetwork roaming=HomeNetwork.parse(OUTPUT.replace("40:00:AB:11:cd:55","12:23:34:45:56:67").replace("80:AB","90:FF"),LAN);
        check(classify(home,LAN,LAN,roaming)==HOME,"different AP and router");
        check(classify(home,LAN,LAN,HomeNetwork.parse("Wifi is connected to \"家里 Wifi\"",LAN))==HOME,"no gateway");
        check(classify(home,LAN,LAN,HomeNetwork.parse(OUTPUT.replace("家里 Wifi","Guest"),LAN))==CONFLICT,"same AP different SSID");
        check(classify(home,LAN,LAN,null)==UNKNOWN,"unverified");
        check(classify(null,LAN,LAN,null)==CONFLICT,"live overlap with recognition off");
        check(classify(home,"192.168.0.0/16",LAN,null)==CONFLICT,"partial overlap");
        check(classify(home,"172.19.0.0/16",LAN,null)==AWAY,"away");
        check(classify(home,"",LAN,null)==AWAY,"no Wi-Fi");
        check(decide(HOME,true,false,true,true)==PAUSE&&decide(HOME,true,false,false,true)==FINISH,"return home");
        check(decide(HOME,false,false,false,true)==FINISH,"at home before start");
        check(decide(CHECKING,true,false,true,true)==WAIT,"probe in flight");
        check(decide(CONFLICT,true,false,true,true)==BLOCK&&decide(UNKNOWN,false,false,false,true)==BLOCK,"no colliding routes");
        check(decide(CONFLICT,false,true,true,true)==WAIT&&decide(AWAY,false,true,true,false)==WAIT,"do not resume on conflict or offline");
        check(decide(AWAY,false,true,true,true)==CONNECT&&decide(AWAY,true,false,true,true)==STAY,"resume exactly once");
        check(decide(OFF,false,false,false,true)==CONNECT,"legacy");
        Context c=new Context();
        Profile p=new Profile(c);p.generate();
        check(!p.homeEnabled&&p.home==null&&!p.resumeAway,"disabled by default");
        p.home=home;p.homeEnabled=true;p.resumeAway=true;p.save();
        JSONObject old=home.json().put("gateway","192.168.123.1").put("mac","80:ab:cd:11:09:33").put("bssid","40:00:ab:11:cd:55");
        p.prefs.edit().putString("homeWifi",old.toString()).apply();
        p=new Profile(c);
        check(p.home.matches(home)&&p.homeEnabled&&p.resumeAway,"legacy preferences");
        check(new JSONObject(p.prefs.getString("homeWifi","")).length()==2,"only SSID and network on disk");
        ProfileArchive.create(c,"其他",p);
        Profile copy=new Profile(c);
        check(copy.homeEnabled&&copy.resumeAway&&copy.home.matches(home),"copy");
        copy.prefs.edit().putString("homeWifi",old.put("ssid","").toString()).apply();
        copy=new Profile(c);
        check(!copy.homeEnabled&&!copy.resumeAway&&!copy.prefs.getAll().containsKey("homeWifi"),"old AP-only profile");
        check(new Profile(c,p.id).home.matches(home)&&new Profile(c).home==null,"per profile");
        byte[] plain=ProfileArchive.exportProfiles(c,null);
        String text=new String(plain,StandardCharsets.UTF_8);
        check(!text.contains("homeWifi")&&!text.contains(home.ssid),"plain privacy");
        char[] pass="testing-home-wifi".toCharArray();
        byte[] backup=ProfileArchive.exportProfiles(c,pass);
        Context restored=new Context();
        ProfileArchive.importProfiles(restored,backup,pass);
        Profile first=new Profile(restored,Profile.ids(restored).get(1));
        check(first.home.matches(home)&&first.homeEnabled&&first.resumeAway,"full restore");
        JSONObject all=new JSONObject(new String(BackupCodec.decrypt(backup,pass),StandardCharsets.UTF_8));
        JSONArray entries=all.getJSONArray("profiles");
        JSONObject wifi=entries.getJSONObject(0).getJSONObject("homeWifi");
        check(wifi.length()==4&&wifi.getString("ssid").equals(home.ssid)&&wifi.getString("network").equals(LAN),"backup fields");
        old.put("enabled",true).put("resumeAway",true);
        entries.getJSONObject(1).put("homeWifi",old);
        entries.getJSONObject(0).put("homeWifi",new JSONObject(old.toString()).put("ssid",home.ssid));
        Context legacy=new Context();
        ProfileArchive.importProfiles(legacy,BackupCodec.encrypt(all.toString().getBytes(StandardCharsets.UTF_8),pass),pass);
        Profile migrated=new Profile(legacy,Profile.ids(legacy).get(1));
        Profile apOnly=new Profile(legacy,Profile.ids(legacy).get(2));
        check(migrated.home.matches(home)&&migrated.homeEnabled&&migrated.resumeAway,"migrate encrypted backup");
        check(apOnly.home==null&&!apOnly.homeEnabled&&!apOnly.resumeAway&&apOnly.publicKey().equals(copy.publicKey()),"keep AP-only tunnel");
        JSONObject bad=new JSONObject(text);
        bad.getJSONArray("profiles").getJSONObject(0).put("homeWifi",home.json().put("enabled",true).put("resumeAway",true));
        try{
            ProfileArchive.importProfiles(new Context(),bad.toString().getBytes(StandardCharsets.UTF_8),null);
            throw new AssertionError("injected plain identity");
        }catch(IllegalArgumentException expected){}
        System.out.println("HomeNetworkTest passed");
    }
}
