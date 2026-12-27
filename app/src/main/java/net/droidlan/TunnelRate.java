package net.droidlan;

import java.util.Locale;

/** One sampler per root session. Policy changes can wake STATS early. */
final class TunnelRate {
    static final int DOWN=1,UP=2;
    // Decimal KB/s, matching the displayed rate. Filter only the arrows.
    private static final int MIN_ARROW_BPS=4_000,DOMINANT_RATIO=4;
    private int activity;
    int activity(){return activity;}
    static int icon(int directions,boolean hotspot){
        switch(directions){
            case DOWN:return hotspot?R.drawable.ap_down:R.drawable.tunnel_down;
            case UP:return hotspot?R.drawable.ap_up:R.drawable.tunnel_up;
            case DOWN|UP:return hotspot?R.drawable.ap_connected:R.drawable.tunnel_connected;
            default:return hotspot?R.drawable.ap_idle:R.drawable.tunnel_idle;
        }
    }
    private static final String[] UNITS={"B/s","KB/s","MB/s","GB/s"};
    private long previous=-1,rx,tx;
    private long rxBps,txBps;
    private boolean measured;
    private String text="正在测量隧道网速…";

    String text(){return text;}
    long rxBps(){return rxBps;}
    long txBps(){return txBps;}
    boolean measured(){return measured;}

    boolean sample(long now,long received,long sent){
        activity=0;
        long elapsed=now-previous;
        boolean reset=previous<0||received<rx||sent<tx;
        if(!reset&&elapsed<1000)return false;
        double down=0,up=0;
        if(reset){
            rxBps=txBps=0;
            measured=false;
        }else{
            down=(received-rx)*1000.0/elapsed;
            up=(sent-tx)*1000.0/elapsed;
            // Ignore light reverse traffic such as ACKs. Evaluate every valid
            // interval, even when rounding gives the same notification text.
            if(down>=MIN_ARROW_BPS&&down*DOMINANT_RATIO>up)activity|=DOWN;
            if(up>=MIN_ARROW_BPS&&up*DOMINANT_RATIO>down)activity|=UP;
            rxBps=Math.round(down);
            txBps=Math.round(up);
            measured=true;
        }
        String next=reset?"正在测量隧道网速…":
                "↓ 下载 "+formatRate(down)+"    ↑ 上传 "+formatRate(up);
        rx=received;tx=sent;previous=now;
        if(next.equals(text))return false;
        text=next;
        return true;
    }

    static String formatBps(long bps){
        return formatRate(Math.max(0L,bps));
    }

    private static String formatRate(double rate){
        int unit=0;
        while(rate>=1000&&unit<UNITS.length-1){rate/=1000;unit++;}
        return String.format(Locale.ROOT,unit==0||rate>=100?"%.0f %s":"%.1f %s",rate,UNITS[unit]);
    }
}
