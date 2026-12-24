package net.droidlan;

import java.util.Locale;

/** One sampler per root session. Policy changes can wake STATS early. */
final class TunnelRate {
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
        long elapsed=now-previous;
        boolean reset=previous<0||received<rx||sent<tx;
        if(!reset&&elapsed<1000)return false;
        if(reset){
            rxBps=txBps=0;
            measured=false;
        }else{
            rxBps=Math.max(0L,Math.round((received-rx)*1000.0/elapsed));
            txBps=Math.max(0L,Math.round((sent-tx)*1000.0/elapsed));
            measured=true;
        }
        String next=reset?"正在测量隧道网速…":
                "↓ 下载 "+format(received-rx,elapsed)+"    ↑ 上传 "+format(sent-tx,elapsed);
        rx=received;tx=sent;previous=now;
        if(next.equals(text))return false;
        text=next;
        return true;
    }

    private static String format(long bytes,long elapsed){
        return formatRate(bytes*1000.0/elapsed);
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
