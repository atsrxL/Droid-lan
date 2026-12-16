package net.droidlan;

import java.util.Base64;
import java.util.Arrays;

/** A single IPv4 WireGuard peer and one unicast VXLAN on an existing LAN bridge.
 * The endpoint is for the tablet only. Only validated public data goes to RouterOS.
 */
final class RouterConfig {
    // In particular, do not dump WireGuard interface details or export private keys.
    static final String INSPECT=
            "/interface/bridge/print without-paging\n"+
            "/interface/list/print without-paging\n"+
            "/interface/list/member/print without-paging\n"+
            "/interface/vxlan/print without-paging\n"+
            ":foreach dlId in=[/interface/wireguard/find] do={\n"+
            "  :local dlName [/interface/wireguard/get $dlId name]\n"+
            "  :put (\"WireGuard \" . $dlName . \" UDP \" . [/interface/wireguard/get $dlId listen-port])\n"+
            "  :put [/interface/wireguard/get $dlId public-key]\n"+
            "  /ip/address/print without-paging where interface=$dlName\n"+
            "}\n";
    String[] v={"","","51820","10.10.0.2","10.10.0.1","100","4789","1360"};
    String wg="wg-droid", vx="vx-droid", bridge="bridge", prefix="24", pvid="", wan="WAN";
    String clientKey="", listen="";
    boolean existing, firewall=true;

    static final int WG=8,VX=9,BRIDGE=10,PREFIX=11,PVID=12,WAN=13,LISTEN=14,CLIENT=15;
    static final class Invalid extends IllegalArgumentException {
        final int field;
        Invalid(int field,String reason){super(reason);this.field=field;}
    }
    String value(int i){
        switch(i){
            case WG:return wg;
            case VX:return vx;
            case BRIDGE:return bridge;
            case PREFIX:return prefix;
            case PVID:return pvid;
            case WAN:return wan;
            case LISTEN:return listen;
            case CLIENT:return clientKey;
            default:return v[i];
        }
    }
    void set(int i,String s){
        switch(i){
            case WG:wg=s;break;
            case VX:vx=s;break;
            case BRIDGE:bridge=s;break;
            case PREFIX:prefix=s;break;
            case PVID:pvid=s;break;
            case WAN:wan=s;break;
            case LISTEN:listen=s;break;
            default:v[i]=s;
        }
    }
    String port(){return listen.isEmpty()?v[2]:listen;}
    private void require(boolean ok,int field,String msg){
        if(!ok)throw new Invalid(field,msg);
    }
    private int number(int field,int min,int max){
        String s=value(field);
        int n=s.matches("[1-9][0-9]{0,7}")?Integer.parseInt(s):-1;
        require(n>=min && n<=max,field,"请输入 "+min+" 到 "+max+" 之间的整数");
        return n;
    }
    private void name(int field){
        String s=value(field);
        require(s.matches("[a-zA-Z0-9_][a-zA-Z0-9_. -]{0,62}") && !s.endsWith(" "),field,
                "名称限 1–63 个英文字母、数字、空格、点、下划线或短横线，开头用字母、数字或下划线");
    }
    private long address(int field){
        String[] a=v[field].split("\\.",-1);
        long ip=0;
        boolean ok=a.length==4;
        for(String s:a){
            if(!s.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(s)>255){ok=false;break;}
            ip=ip*256+Integer.parseInt(s);
        }
        long first=ip>>>24;
        require(ok && first>0 && first<224 && first!=127,field,"请输入单播 IPv4 地址，不带掩码");
        return ip;
    }
    private void key(int field){
        String s=value(field);
        require(s.matches("[A-Za-z0-9+/]{43}="),field,"请填写 44 位 WireGuard 公钥");
        byte[] bytes=Base64.getDecoder().decode(s);
        require(!Arrays.equals(bytes,new byte[32]) && Base64.getEncoder().encodeToString(bytes).equals(s),
                field,"WireGuard 公钥无效");
    }
    void routerKey(){
        key(1);
        require(!v[1].equals(clientKey),1,"请粘贴路由器公钥，不能使用平板公钥");
    }
    enum Mode {
        BOTH, WG_ONLY, VX_ONLY;

        static Mode parse(String mode){
            if("both".equals(mode))return BOTH;
            if("wg".equals(mode))return WG_ONLY;
            if("vx".equals(mode))return VX_ONLY;
            throw new IllegalArgumentException("Unknown wizard mode: "+mode);
        }
    }

    private void endpoint(){
        String host=v[0];
        if(host.matches("[0-9.]+"))address(0);
        else require(host.length()<=253 && host.matches("(?i)[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*"),
                0,"请填写公网 IPv4 或域名，不要带协议、路径或端口");
        number(2,1,65535);
        if(!listen.isEmpty())number(LISTEN,1,65535);
        key(CLIENT);
    }
    void validate(int through){validate(through,Mode.BOTH);}
    void validate(int through,Mode mode){
        boolean configureWG=mode!=Mode.VX_ONLY;
        if(configureWG)endpoint();
        if(through==0)return;
        name(WG);
        long tablet=address(3),router=address(4);
        require(tablet!=router,4,"路由器和平板必须使用不同的隧道地址");
        if(configureWG)require(!v[0].equals(v[3])&&!v[0].equals(v[4]),4,"隧道地址不能与公网入口相同");
        int bits=number(PREFIX,1,30);
        long mask=(1L<<(32-bits))-1;
        require((tablet&~mask)==(router&~mask),PREFIX,"请将两端地址放在同一个隧道子网中");
        require((tablet&mask)!=0 && (tablet&mask)!=mask,3,"平板地址不能是网络地址或广播地址");
        require((router&mask)!=0 && (router&mask)!=mask,4,"路由器地址不能是网络地址或广播地址");
        if(configureWG && v[0].matches("[0-9.]+"))
            require((address(0)&~mask)!=(router&~mask),PREFIX,"入口不能位于隧道子网内");
        if(configureWG && (existing || !v[1].trim().isEmpty()))routerKey();
        if(mode==Mode.WG_ONLY){
            if(firewall)name(WAN);
            return;
        }
        if(through==1)return;
        name(VX);name(BRIDGE);
        require(!vx.equals(wg),VX,"VXLAN 和 WireGuard 接口不能同名");
        require(!bridge.equals(wg)&&!bridge.equals(vx),BRIDGE,"网桥和隧道接口不能同名");
        number(5,1,16777215);
        number(6,1,65535);
        if(configureWG)require(!v[6].equals(port()),6,"VXLAN 和 WireGuard 不能使用同一监听端口");
        number(7,576,1370);
        if(!pvid.isEmpty())number(PVID,1,4094);
        if(firewall && configureWG)name(WAN);
    }

    private static String quote(String checked){return "\""+checked+"\"";}
    private static void guard(StringBuilder b,String expr,String msg){
        b.append("  :if (").append(expr).append(") do={ :error \"Droid LAN: ").append(msg).append("\" }\n");
    }
    String showKey(){
        name(WG);
        return ":put [/interface/wireguard/get [find where name="+quote(wg)+"] public-key]";
    }
    String script(){return script(Mode.BOTH);}
    String script(Mode mode){
        validate(2,mode);
        boolean configureWG=mode!=Mode.VX_ONLY, configureVX=mode!=Mode.WG_ONLY;
        String w=quote(wg), x=quote(vx), lan=quote(bridge), pub=quote(clientKey);
        String cidr=v[4]+"/"+prefix;
        // RouterOS 7.24 /ip/address returns a string. A bare CIDR is an
        // ip-prefix literal and silently fails equality in "find where".
        String addressMatch="address="+quote(cidr);
        StringBuilder b=new StringBuilder("{\n");
        b.append("  :put \"Droid LAN - checking RouterOS configuration\"\n");
        if(configureVX){
            guard(b,"[:len [/interface/bridge/find where name="+lan+"]] = 0","LAN bridge missing");
            if(!pvid.isEmpty())
                guard(b,"[/interface/bridge/get [find where name="+lan+"] vlan-filtering] = false","PVID needs VLAN filtering");
            guard(b,"[:len [/interface/find where name="+x+"]] > 0","VXLAN name already used");
            guard(b,"[:len [/interface/vxlan/find where vni="+v[5]+"]] > 0","VNI already used");
        }
        if(firewall){
            if(configureWG)guard(b,"[:len [/interface/list/find where name="+quote(wan)+"]] = 0","WAN list missing");
            b.append("  :local dlInput [/ip/firewall/filter/find where chain=input]\n");
            guard(b,"[:len $dlInput] = 0","Set up input firewall first");
        }
        if(existing || !configureWG){
            guard(b,"[:len [/interface/wireguard/find where name="+w+"]] = 0","WireGuard interface missing");
            if(configureWG){
                guard(b,"[/interface/wireguard/get [find where name="+w+"] listen-port] != "+port(),"Wrong listen port");
                guard(b,"[/interface/wireguard/get [find where name="+w+"] public-key] != "+quote(v[1]),"Wrong router public key");
            }else{
                guard(b,"[/interface/wireguard/get [find where name="+w+"] listen-port] = "+v[6],"VXLAN port conflicts with WireGuard");
                b.append("  :local dlHasPeer false\n");
                b.append("  :foreach dlPeer in=[/interface/wireguard/peers/find where interface=").append(w).append(" and disabled=no] do={\n");
                b.append("    :foreach dlNet in=[/interface/wireguard/peers/get $dlPeer allowed-address] do={\n");
                b.append("      :if (").append(v[3]).append(" in $dlNet) do={ :set dlHasPeer true }\n");
                b.append("    }\n  }\n");
                guard(b,"$dlHasPeer = false","No active WireGuard peer allows "+v[3]);
            }
            guard(b,"[:len [/ip/address/find where interface="+w+" and "+addressMatch+"]] = 0","Verify WireGuard address and prefix: "+cidr);
            if(configureWG)guard(b,"[:len [/interface/wireguard/peers/find where interface="+w+" and public-key="+pub+"]] > 0","Peer already exists");
        }else{
            guard(b,"[:len [/interface/find where name="+w+"]] > 0","WireGuard name already used");
            guard(b,"[:len [/interface/wireguard/find where listen-port="+port()+"]] > 0","WireGuard listen port already used");
            guard(b,"[:len [/ip/address/find where "+addressMatch+"]] > 0","WireGuard address already used");
            b.append("  /interface/wireguard/add name=").append(w).append(" listen-port=").append(port()).append(" mtu=1420\n");
            b.append("  /ip/address/add address=").append(cidr).append(" interface=").append(w).append('\n');
        }
        if(configureWG){
            b.append("  /interface/wireguard/peers/add interface=").append(w).append(" public-key=").append(pub)
                    .append(" allowed-address=").append(v[3]).append("/32 comment=\"Droid LAN tablet\"\n");
        }
        if(configureVX){
            b.append("  /interface/vxlan/add name=").append(x).append(" vni=").append(v[5]).append(" port=").append(v[6])
                    .append(" local-address=").append(v[4]).append(" mtu=1500\n");
            b.append("  /interface/vxlan/vteps/add interface=").append(x).append(" remote-ip=").append(v[3]).append('\n');
        }
        if(firewall){
            if(configureWG)b.append("  /ip/firewall/filter/add chain=input action=accept protocol=udp in-interface-list=").append(quote(wan))
                    .append(" dst-port=").append(port()).append(" place-before=($dlInput->0) comment=\"Droid LAN WireGuard\"\n");
            if(configureVX)b.append("  /ip/firewall/filter/add chain=input action=accept protocol=udp in-interface=").append(w)
                    .append(" src-address=").append(v[3]).append(" dst-address=").append(v[4]).append(" dst-port=").append(v[6])
                    .append(" place-before=($dlInput->0) comment=\"Droid LAN VXLAN\"\n");
        }
        if(configureVX){
            b.append("  /interface/bridge/port/add bridge=").append(lan).append(" interface=").append(x);
            if(!pvid.isEmpty())b.append(" pvid=").append(pvid).append(" ingress-filtering=yes frame-types=admit-only-untagged-and-priority-tagged");
            b.append('\n');
        }
        if(configureWG)b.append("  :put \"Droid LAN - router public key:\"\n  ").append(showKey()).append('\n');
        b.append("}\n");
        return b.toString();
    }
}
