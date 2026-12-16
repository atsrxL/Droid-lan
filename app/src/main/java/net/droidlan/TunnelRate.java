package net.droidlan;

import java.util.Locale;

/** One sampler per root session. Policy changes can wake STATS early. */
final class TunnelRate {
    private static final String[] UNITS={"B/s","KB/s","MB/s","GB/s"};
    private long previous=-1,rx,tx;
    private String text="正在测量隧道网速…";

    String text(){return text;}

    boolean sample(long now,long received,long sent){
        long elapsed=now-previous;
        boolean reset=previous<0||received<rx||sent<tx;
        if(!reset&&elapsed<1000)return false;
        String next=reset?"正在测量隧道网速…":
                "↓ 下载 "+format(received-rx,elapsed)+"    ↑ 上传 "+format(sent-tx,elapsed);
        rx=received;tx=sent;previous=now;
        if(next.equals(text))return false;
        text=next;
        return true;
    }

    private static String format(long bytes,long elapsed){
        double rate=bytes*1000.0/elapsed;
        int unit=0;
        while(rate>=1000&&unit<UNITS.length-1){rate/=1000;unit++;}
        return String.format(Locale.ROOT,unit==0||rate>=100?"%.0f %s":"%.1f %s",rate,UNITS[unit]);
    }
}
