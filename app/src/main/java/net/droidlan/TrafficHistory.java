package net.droidlan;

import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Process-local only. Never forwarded to the tunnel log or included in profiles. */
final class TrafficHistory {
    static final int LIMIT=100;

    enum Path {
        ALL("全部"), DIRECT("直连"), VX("VXLAN"), WG("WireGuard"), OTHER("其他"), DNS("DNS");
        final String label;
        Path(String label){this.label=label;}

        static Path from(String device){
            if(device.equals("dltap0"))return VX;
            if(device.equals("dlwg0"))return WG;
            if(device.startsWith("wlan")||device.startsWith("swlan")||device.startsWith("rmnet")
                    ||device.startsWith("ccmni")||device.startsWith("eth")||device.startsWith("usb")
                    ||device.startsWith("v4-wlan")||device.startsWith("v4-rmnet"))return DIRECT;
            return OTHER; // A third-party TUN, for example, is not proof of direct access.
        }
    }

    static final class Record {
        final long time;
        final String device,local,ip,protocol,domain,source,prefix,gateway;
        final String token,qtype,answers,status;
        private volatile Record reply;
        final int port,table;
        final Path path;

        Record(String line)throws JSONException{
            JSONObject o=new JSONObject(line);
            time=o.getLong("Time");
            device=o.getString("Device");
            local=o.getString("Local");
            ip=o.getString("IP");
            protocol=o.getString("Protocol");
            port=o.getInt("Port");
            domain=o.getString("Domain");
            source=o.getString("Source");
            token=o.optString("Token");qtype=o.optString("Qtype");
            answers=o.optString("Answers");status=o.optString("Status");
            table=o.optInt("Table");
            prefix=o.optString("Prefix");
            gateway=o.optString("Gateway");
            path=Path.from(device);
        }
        boolean query(){return source.equals("query");}
        String ips(){Record r=reply;return r==null?"":r.answers;}
        String answerText(){
            Record r=reply;
            if(r==null)return "未观察到完整应答";
            if(!r.answers.isEmpty())return r.answers.replace(",","\n");
            return "NOERROR".equals(r.status)?"应答中无返回 IP":r.status.equals("TRUNCATED")?"应答被截断":r.status;
        }
        String title(){return domain.isEmpty()?ip:domain;}
        String subtitle(){
            if(query())return "DNS"+(qtype.isEmpty()?"":" "+qtype)+" · "+ip+" · "+protocol;
            return (domain.isEmpty()?"":ip+"  ·  ")+protocol+" "+port;
        }
        String domainNote(){
            if(query())return "这里显示解析服务器的上游应答。应用实际使用的地址可能受缓存或 IPv6 策略影响。";
            if(!domain.isEmpty())return "域名来自近期 DNS 应答关联，不能据此确认应用请求的完整网址。";
            return "没有唯一的 DNS 关联。加密 DNS、缓存、共享 IP 或直接访问 IP 都可能导致域名缺失。";
        }
        String routeNote(){
            if(path==Path.WG)return "经 WireGuard 隧道发出，可能包含 VXLAN 的外层 UDP 流量。";
            if(path==Path.VX)return "经 VXLAN 虚拟网卡发出，由 WireGuard 承载。";
            if(path==Path.DIRECT)return "经本机网络接口发出，可能包含 WireGuard 的外层流量。";
            return "已观察到实际接口，无法确认该接口的后续转发路径。";
        }
    }

    static final class Result {
        final List<Record> rows=new ArrayList<>();
        final int[] counts=new int[Path.values().length];
        int count(Path p){return counts[p.ordinal()];}
    }
    private final ArrayDeque<Record> recent=new ArrayDeque<>();
    synchronized void add(Record r){
        if("dns-result".equals(r.source)){
            if(r.token.isEmpty())return;
            for(Record q:recent)if(q.query()&&q.reply==null&&q.token.equals(r.token)&&q.ip.equals(r.ip)
                    &&q.domain.equals(r.domain)&&q.device.equals(r.device)&&q.protocol.equals(r.protocol)&&q.qtype.equals(r.qtype)){
                q.reply=r;break;
            }
            return; // Ignore late replies after a clear, expiry or eviction.
        }
        recent.addFirst(r);
        while(recent.size()>LIMIT)recent.removeLast();
    }
    synchronized void clear(){recent.clear();}
    synchronized int size(){return recent.size();}

    synchronized Result find(String query,Path path,boolean exactIP){
        Result result=new Result();
        String term=query.trim().toLowerCase(Locale.ROOT);
        for(Record r:recent){
            String ips=r.ips();
            if(exactIP?!r.ip.equals(term)&&!(","+ips+",").contains(","+term+","):
                    !r.ip.contains(term)&&!r.domain.contains(term)&&!ips.contains(term))continue;
            result.counts[Path.ALL.ordinal()]++;
            result.counts[r.path.ordinal()]++;
            if(r.query())result.counts[Path.DNS.ordinal()]++;
            if(path==Path.ALL||path==r.path||path==Path.DNS&&r.query())result.rows.add(r);
        }
        return result;
    }
}
