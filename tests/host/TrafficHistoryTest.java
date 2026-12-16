package net.droidlan;

import net.droidlan.TrafficHistory.Path;
import net.droidlan.TrafficHistory.Record;
import org.json.JSONObject;

public final class TrafficHistoryTest {
    private static Record entry(String dev,String ip,String host,String source,int port)throws Exception{
        return new Record(new JSONObject().put("Device",dev).put("Local","192.0.2.5").put("Time",1000L)
            .put("IP",ip).put("Port",port).put("Protocol",port==53?"UDP":"TCP").put("Domain",host)
            .put("Source",source).toString());
    }
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        TrafficHistory h=new TrafficHistory();
        h.add(entry("wlan0","192.0.2.1","nas.home.arpa","query",53));
        h.add(entry("rmnet_data1","2001:db8::20","","",853));
        h.add(entry("dltap0","192.168.123.10","nas.home.arpa","answer",443));
        h.add(entry("dltap0","192.168.123.100","","",80));
        h.add(entry("dlwg0","10.20.20.1","","",443));
        h.add(entry("tun0","198.51.100.10","","",443));
        TrafficHistory.Result all=h.find("",Path.ALL,false);
        check(all.count(Path.ALL)==6&&all.count(Path.DIRECT)==2&&all.count(Path.VX)==2);
        check(all.count(Path.WG)==1&&all.count(Path.OTHER)==1);
        check(all.rows.get(0).path==Path.OTHER&&all.rows.get(0).title().equals("198.51.100.10"));
        check(all.rows.get(5).query()&&all.rows.get(5).subtitle().startsWith("DNS"));
        check(h.find(" NAS.Home.ARPA ",Path.ALL,false).rows.size()==2);
        check(h.find("NAS",Path.VX,false).rows.size()==1);
        check(h.find("2001:DB8",Path.DIRECT,false).rows.size()==1);
        check(h.find("192.168.123.10",Path.VX,false).rows.size()==2);
        check(h.find("192.168.123.10",Path.VX,true).rows.size()==1);
        check(all.count(Path.DNS)==1&&h.find("",Path.DNS,false).rows.get(0).answerText().contains("未观察"));
        JSONObject query=new JSONObject().put("Device","dltap0").put("Local","192.168.123.8").put("Time",2000L)
            .put("IP","198.18.0.2").put("Port",53).put("Protocol","TCP").put("Domain","site.test")
            .put("Source","query").put("Token","token123").put("Qtype","A");
        Record row=new Record(query.toString());h.add(row);
        query.put("Source","dns-result").put("Status","NOERROR").put("Answers","198.18.1.58,198.18.1.59");
        h.add(new Record(query.put("Device","wlan0").toString()));check(row.ips().isEmpty());
        h.add(new Record(query.put("Device","dltap0").toString()));
        check(h.size()==7&&row.answerText().equals("198.18.1.58\n198.18.1.59"));
        check(h.find("198.18.1.5",Path.DNS,false).rows.get(0)==row&&h.find("198.18.1.5",Path.DNS,true).rows.isEmpty());
        check(h.find("198.18.1.59",Path.VX,true).rows.get(0)==row);
        h.clear();h.add(new Record(query.toString()));check(h.size()==0);
        for(int i=0;i<108;i++)h.add(entry("dlwg0","10.20.20.1","","",4000+i));
        TrafficHistory.Result recent=h.find("",Path.ALL,false);
        check(h.size()==100&&recent.rows.get(0).port==4107&&recent.rows.get(99).port==4008);
        h.clear();check(h.size()==0&&h.find("",Path.ALL,false).rows.isEmpty());
        System.out.println("Traffic history: classification, metadata, search, exact IP and retention OK");
    }
}
