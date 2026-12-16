package net.droidlan;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class RouterConfigTest {
    // Mirror Profile.defaults so the standalone test has no Android dependency.
    private static final String[] DEFAULTS = {
        "", "", "51820", "10.10.0.2", "10.10.0.1", "100", "4789", "1360"
    };
    private static final String WG = "/interface/wireguard/add";
    private static final String ADDRESS = "/ip/address/add";
    private static final String PEER = "/interface/wireguard/peers/add";
    private static final String VXLAN = "/interface/vxlan/add";
    private static final String VTEP = "/interface/vxlan/vteps/add";
    private static final String PORT = "/interface/bridge/port/add";
    private static final String FILTER = "/ip/firewall/filter/add";

    private static String key(int seed) {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (seed + i);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static RouterConfig sample() {
        RouterConfig c = new RouterConfig();
        c.v[0] = "vpn.example.org";
        c.clientKey = key(17);
        c.wg = "wg-test";
        c.vx = "vx-test";
        c.bridge = "br-test";
        c.wan = "EXT";
        c.prefix = "28";
        c.v[2] = "53123";
        c.v[3] = "172.20.4.22";
        c.v[4] = "172.20.4.17";
        c.v[5] = "70603";
        c.v[6] = "4971";
        c.v[7] = "1300";
        return c;
    }

    private static void defaults() {
        check(!Pattern.compile("/(add|set|remove|reset|enable|disable|export)(\\s|$)|private-key")
                .matcher(RouterConfig.INSPECT).find(), "unexpected change or secret in inspection commands");
        RouterConfig a = new RouterConfig();
        RouterConfig b = new RouterConfig();
        check(Arrays.equals(DEFAULTS, a.v), "unexpected profile defaults");
        check(a.v != b.v, "instances share v");
        a.v[2] = "60000";
        check(Arrays.equals(DEFAULTS, b.v) && Arrays.equals(DEFAULTS, new RouterConfig().v),
                "editing v changed another instance or the defaults");
        check("wg-droid".equals(a.wg) && "vx-droid".equals(a.vx)
                && "bridge".equals(a.bridge), "unexpected default interface names");
        check("24".equals(a.prefix) && "".equals(a.pvid) && "WAN".equals(a.wan),
                "unexpected prefix, PVID or WAN list default");
        check("".equals(a.clientKey) && !a.existing && a.firewall, "unexpected key or mode defaults");
    }

    // Read literal arguments from each add command. Quoted comments (including
    // spaces or key=value text) are consumed as one argument.
    private static final Pattern ARG = Pattern.compile(
            "(?:^|\\s)([\\w-]+)=(?:\"((?:\\\\.|[^\"\\\\])*)\"|([^\\s;]+))");

    private static List<Map<String, String>> commands(String script, String path) {
        List<Map<String, String>> result = new ArrayList<>();
        String logicalLines = script.replaceAll("\\\\[ \\t]*\\r?\\n[ \\t]*", " ");
        for (String part : logicalLines.split("(?:\\r?\\n|;(?=\\s*/))")) {
            String[] words = part.trim().split("\\s+", 2);
            if (!path.equals(words[0])) continue;
            Map<String, String> args = new LinkedHashMap<>();
            if (words.length == 2) {
                Matcher m = ARG.matcher(words[1]);
                while (m.find()) {
                    String value = m.group(2) == null ? m.group(3) : m.group(2);
                    check(args.put(m.group(1), value) == null, "duplicate argument in " + part);
                }
            }
            result.add(args);
        }
        return result;
    }

    private static Map<String, String> one(String script, String path) {
        List<Map<String, String>> rows = commands(script, path);
        check(rows.size() == 1, "expected one " + path + ", found " + rows.size());
        return rows.get(0);
    }

    private static void expect(Map<String, String> row, String... pairs) {
        for (int i = 0; i < pairs.length; i += 2) {
            check(pairs[i + 1].equals(row.get(pairs[i])),
                    "expected " + pairs[i] + "=" + pairs[i + 1] + " in " + row);
        }
    }

    private static void firewall(String script, RouterConfig c) {
        List<Map<String, String>> rows = commands(script, FILTER);
        if (!c.firewall) {
            check(rows.isEmpty(), "filter rules emitted with firewall disabled");
            return;
        }
        boolean outer = false;
        boolean inner = false;
        for (Map<String, String> row : rows) {
            if (!"accept".equals(row.get("action"))) continue;
            String port = row.get("dst-port");
            if (c.v[2].equals(port)) {
                expect(row, "chain", "input", "protocol", "udp", "in-interface-list", c.wan);
                outer = true;
            } else if (c.v[6].equals(port)) {
                expect(row, "chain", "input", "protocol", "udp", "in-interface", c.wg);
                String source = row.get("src-address");
                check(c.v[3].equals(source) || (c.v[3] + "/32").equals(source),
                        "VXLAN input must be limited to the client tunnel IP: " + row);
                inner = true;
            }
        }
        check(outer && inner, "missing WAN WireGuard or tunnel VXLAN input rule");
    }

    private static void topology(RouterConfig c) {
        String script = c.script();
        check(script != null && !script.trim().isEmpty(), "empty CLI");
        String addressFind="/ip/address/find where "+
                (c.existing ? "interface=\""+c.wg+"\" and " : "")+
                "address=\""+c.v[4]+"/"+c.prefix+"\"";
        check(script.contains(addressFind + "]"), "RouterOS find must match the CIDR as a string");
        if (c.existing) {
            check(commands(script, WG).isEmpty(), "recreated existing WireGuard interface");
            check(commands(script, ADDRESS).isEmpty(), "reassigned existing tunnel address");
        } else {
            expect(one(script, WG), "name", c.wg, "listen-port", c.v[2]);
            expect(one(script, ADDRESS), "interface", c.wg, "address", c.v[4] + "/" + c.prefix);
        }
        Map<String, String> peer = one(script, PEER);
        expect(peer, "interface", c.wg, "public-key", c.clientKey, "allowed-address", c.v[3] + "/32");
        check(!peer.containsKey("endpoint-address"), "roaming peer has a fixed endpoint");
        expect(one(script, VXLAN), "name", c.vx, "vni", c.v[5], "port", c.v[6],
                "local-address", c.v[4]);
        expect(one(script, VTEP), "interface", c.vx, "remote-ip", c.v[3]);
        Map<String, String> port = one(script, PORT);
        expect(port, "bridge", c.bridge, "interface", c.vx);
        if (c.pvid.isEmpty()) check(!port.containsKey("pvid"), "unexpected explicit PVID");
        else expect(port, "pvid", c.pvid);
        firewall(script, c);
    }

    private static void modes() {
        RouterConfig c = sample();
        topology(c);
        String initial = c.script();
        check(!initial.contains("private-key") && !initial.contains(c.v[0]), "unexpected secret or endpoint in CLI");
        check(initial.contains(c.showKey()) && initial.startsWith("{") && initial.trim().endsWith("}"),
                "CLI must be one block with public key output");
        check(initial.indexOf("VNI already used") < initial.indexOf(WG), "VNI guard comes too late");
        c.listen = "59431";
        String mapped = c.script();
        expect(one(mapped, WG), "listen-port", c.listen);
        check(!mapped.contains(c.v[2]), "used mapped public port inside the router");
        for (Map<String, String> row : commands(mapped,FILTER))
            if (row.containsKey("in-interface-list")) expect(row,"dst-port",c.listen);
        c.listen = "";
        c.v[1] = "   ";
        topology(c);
        c.existing = true;
        c.v[1] = key(89);
        c.pvid = "123";
        topology(c);
        c.firewall = false;
        topology(c);
        check(!c.script().contains("/ip/firewall/"), "manual firewall must skip input rules");
        check(!c.script().contains("/interface/list/"), "manual firewall must not require WAN list");
    }

    private static void wireGuardOnly() {
        RouterConfig c = sample();
        RouterConfig.Mode mode = RouterConfig.Mode.parse("wg");
        c.bridge = c.vx = c.pvid = "";
        Arrays.fill(c.v, 5, 8, "");
        String script = c.script(mode);
        expect(one(script, WG), "name", c.wg, "listen-port", c.v[2]);
        expect(one(script, ADDRESS), "interface", c.wg, "address", c.v[4] + "/" + c.prefix);
        expect(one(script, PEER), "public-key", c.clientKey, "allowed-address", c.v[3] + "/32");
        expect(one(script, FILTER), "in-interface-list", c.wan, "dst-port", c.port());
        check(!script.contains("/interface/bridge") && !script.contains("/interface/vxlan")
                && script.contains(c.showKey()), "WG-only script includes overlay setup or omits router key");
        c.existing = true;
        c.v[1] = key(89);
        c.firewall = false;
        script = c.script(mode);
        check(commands(script, WG).isEmpty() && commands(script, ADDRESS).isEmpty()
                && !script.contains("/ip/firewall/"), "WG-only reuse changed interface or firewall");
        expect(one(script, PEER), "interface", c.wg);
        c.v[1] = "";
        rejectsField(c, mode, 1);
    }

    private static void vxlanOnly() {
        RouterConfig c = sample();
        RouterConfig.Mode mode = RouterConfig.Mode.parse("vx");
        c.clientKey = c.wan = c.listen = "";
        Arrays.fill(c.v, 0, 3, "");
        c.pvid = "123";
        String script = c.script(mode);
        expect(one(script, VXLAN), "name", c.vx, "vni", c.v[5], "port", c.v[6], "local-address", c.v[4]);
        expect(one(script, VTEP), "interface", c.vx, "remote-ip", c.v[3]);
        expect(one(script, PORT), "bridge", c.bridge, "interface", c.vx, "pvid", c.pvid);
        expect(one(script, FILTER), "in-interface", c.wg, "src-address", c.v[3],
                "dst-address", c.v[4], "dst-port", c.v[6]);
        check(commands(script, WG).isEmpty() && commands(script, ADDRESS).isEmpty()
                && commands(script, PEER).isEmpty(), "VXLAN-only script modifies WireGuard");
        check(!script.contains("public-key") && !script.contains("/interface/list/")
                && !script.contains("in-interface-list"), "VXLAN-only script depends on key or WAN");
        int add = script.indexOf(VXLAN);
        for (String guard : new String[] {
                "/interface/wireguard/find where name=\"" + c.wg + "\"",
                "/interface/wireguard/peers/find where interface=\"" + c.wg + "\"",
                "/ip/address/find where interface=\"" + c.wg + "\" and address=\"" + c.v[4] + "/" + c.prefix + "\""
        }) {
            check(script.contains(guard) && script.indexOf(guard) < add, "missing prerequisite: " + guard);
        }
        c.firewall = false;
        c.existing = true;
        check(!c.script(mode).contains("/ip/firewall/"), "manual VXLAN firewall adds rules");
        c.v[3] = c.v[4];
        rejectsField(c, mode, 4);
        c.wg = "";
        rejectsField(c, mode, RouterConfig.WG);
    }

    private static void rejectsField(RouterConfig c, RouterConfig.Mode mode, int field) {
        try {
            c.script(mode);
        } catch (RouterConfig.Invalid invalid) {
            check(invalid.field == field, "unexpected invalid field: " + invalid.field);
            return;
        }
        throw new AssertionError("accepted invalid field " + field + " in " + mode);
    }

    private static void rejects(String label, Consumer<RouterConfig> edit) {
        RouterConfig c = sample();
        edit.accept(c);
        try {
            c.script();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("accepted " + label);
    }

    private static void keysAndAddresses() {
        String zero = Base64.getEncoder().encodeToString(new byte[32]);
        for (String bad : new String[] {"", "  ", "???", key(17).substring(4), zero}) {
            rejects("invalid client key [" + bad + "]", c -> c.clientKey = bad);
            rejects("invalid existing router key [" + bad + "]", c -> {
                c.existing = true;
                c.v[1] = bad;
            });
        }
        rejects("malformed supplied router key", c -> c.v[1] = "bad");
        rejects("router key equal to client key", c -> {
            c.existing = true;
            c.v[1] = c.clientKey;
        });
        rejects("identical tunnel IPs", c -> c.v[3] = c.v[4]);
        rejects("endpoint equal to client tunnel IP", c -> c.v[0] = c.v[3]);
        rejects("endpoint equal to router tunnel IP", c -> c.v[0] = c.v[4]);
        rejects("client outside router prefix", c -> c.v[3] = "172.20.4.33");
        RouterConfig adjacent = sample();
        adjacent.prefix = "30";
        adjacent.v[3] = "172.20.4.18";
        topology(adjacent);
        for (int index : new int[] {3, 4}) {
            for (String ip : new String[] {"172.20.4.256", "172.20.4", "172.20.4.19/28",
                    "172.20.4.16", "172.20.4.31"}) {
                rejects("v[" + index + "]=" + ip, c -> c.v[index] = ip);
            }
        }
    }

    private static void boundaries() {
        for (int index : new int[] {2, 5, 6, 7}) {
            int min = index == 7 ? 576 : 1;
            int max = index == 7 ? 1370 : index == 5 ? 16777215 : 65535;
            for (int value : new int[] {min, max}) {
                RouterConfig c = sample();
                c.v[index] = Integer.toString(value);
                topology(c);
            }
            for (String bad : new String[] {String.valueOf(min - 1), String.valueOf(max + 1),
                    "999999999999999999999", "1.5"}) {
                rejects("v[" + index + "]=" + bad, c -> c.v[index] = bad);
            }
        }
        for (String pvid : new String[] {"1", "4094"}) {
            RouterConfig c = sample();
            c.pvid = pvid;
            topology(c);
        }
        for (String bad : new String[] {"0", "4095", "-1"}) {
            rejects("PVID " + bad, c -> c.pvid = bad);
        }
        for (String bad : new String[] {"-1", "33", "24/24"}) {
            rejects("prefix " + bad, c -> c.prefix = bad);
        }
    }

    private static void injection() {
        for (String bad : new String[] {"x;y", "x\"y", "x\ny", "$name", "[value]", "x\\y"}) {
            rejects("WireGuard name " + bad, c -> c.wg = bad);
            rejects("VXLAN name " + bad, c -> c.vx = bad);
            rejects("bridge name " + bad, c -> c.bridge = bad);
            rejects("WAN list " + bad, c -> c.wan = bad);
        }
        for (int i = 0; i < DEFAULTS.length; i++) {
            final int index = i;
            rejects("separator in v[" + index + "]", c -> c.v[index] += ";x");
        }
        rejects("separator in PVID", c -> c.pvid = "2;x");
        rejects("separator in prefix", c -> c.prefix = "28;x");
        rejects("separator in router port", c -> c.listen = "12345;x");
        rejects("same UDP port", c -> c.listen = c.v[6]);
        rejects("interface collision", c -> c.vx = c.wg);
        rejects("bridge collision", c -> c.bridge = c.vx);
        rejects("separator in client key", c -> c.clientKey += ";x");
    }

    public static void main(String[] args) {
        defaults();
        modes();
        wireGuardOnly();
        vxlanOnly();
        keysAndAddresses();
        boundaries();
        injection();
        System.out.println("RouterConfigTest passed");
    }
}
