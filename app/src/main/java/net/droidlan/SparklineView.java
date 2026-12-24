package net.droidlan;

import android.content.Context;
import android.graphics.*;
import android.view.View;

/** Surge-style dual-series real-time tunnel throughput sparkline (download + upload). */
final class SparklineView extends View {
    private final Palette ui;
    private final float dp;
    private final Paint grid=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lineDown=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lineUp=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillDown=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillUp=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path downPath=new Path(),downArea=new Path(),upPath=new Path(),upArea=new Path();
    private final long[] rx=new long[TunnelService.RATE_SLOTS];
    private final long[] tx=new long[TunnelService.RATE_SLOTS];
    private int count;
    private boolean active;
    private int lastSamples=-1;
    private long lastRx=-1,lastTx=-1;
    private boolean initialized;

    SparklineView(Context context,Palette palette){
        super(context);
        ui=palette;
        dp=context.getResources().getDisplayMetrics().density;
        grid.setStyle(Paint.Style.STROKE);
        grid.setStrokeWidth(Math.max(1f,dp*.8f));
        grid.setColor(ui.line);
        grid.setPathEffect(new DashPathEffect(new float[]{dp*2.5f,dp*3f},0));

        lineDown.setStyle(Paint.Style.STROKE);
        lineDown.setStrokeWidth(dp*1.8f);
        lineDown.setStrokeCap(Paint.Cap.ROUND);
        lineDown.setStrokeJoin(Paint.Join.ROUND);
        lineDown.setColor(ui.active);

        lineUp.setStyle(Paint.Style.STROKE);
        lineUp.setStrokeWidth(dp*1.4f);
        lineUp.setStrokeCap(Paint.Cap.ROUND);
        lineUp.setStrokeJoin(Paint.Join.ROUND);
        lineUp.setColor(ui.primary);

        fillDown.setStyle(Paint.Style.FILL);
        fillUp.setStyle(Paint.Style.FILL);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void update(boolean online){
        int samples;
        long curRx,curTx;
        synchronized(TunnelService.class){
            samples=TunnelService.rateSamples;
            curRx=TunnelService.rxRate;
            curTx=TunnelService.txRate;
            if(initialized&&online==active&&samples==lastSamples&&curRx==lastRx&&curTx==lastTx)return;
            count=samples;
            System.arraycopy(TunnelService.rxHistory,0,rx,0,rx.length);
            System.arraycopy(TunnelService.txHistory,0,tx,0,tx.length);
        }
        initialized=true;active=online;lastSamples=samples;lastRx=curRx;lastTx=curTx;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas){
        float w=getWidth(),h=getHeight();
        if(w<=0||h<=0)return;
        float top=dp*3f,bottom=h-dp*2f,span=Math.max(1f,bottom-top);
        canvas.drawLine(0,top+span*.25f,w,top+span*.25f,grid);
        canvas.drawLine(0,top+span*.65f,w,top+span*.65f,grid);

        if(!active){
            lineDown.setAlpha(45);
            canvas.drawLine(0,bottom-dp*1f,w,bottom-dp*1f,lineDown);
            lineDown.setAlpha(255);
            return;
        }
        int slots=TunnelService.RATE_SLOTS;
        long max=1024L;
        for(int i=0;i<count;i++){
            if(rx[i]>max)max=rx[i];
            if(tx[i]>max)max=tx[i];
        }
        fillDown.setShader(new LinearGradient(0,top,0,bottom,
                (ui.active&0x00ffffff)|0x44000000,(ui.active&0x00ffffff)|0x04000000,Shader.TileMode.CLAMP));
        fillUp.setShader(new LinearGradient(0,top,0,bottom,
                (ui.primary&0x00ffffff)|0x30000000,(ui.primary&0x00ffffff)|0x02000000,Shader.TileMode.CLAMP));

        buildSeries(downPath,downArea,rx,count,slots,max,w,top,bottom,span);
        buildSeries(upPath,upArea,tx,count,slots,max,w,top,bottom,span);
        canvas.drawPath(downArea,fillDown);
        canvas.drawPath(upArea,fillUp);
        canvas.drawPath(upPath,lineUp);
        canvas.drawPath(downPath,lineDown);
    }

    private void buildSeries(Path stroke,Path area,long[] data,int n,int slots,long max,
            float w,float top,float bottom,float span){
        stroke.reset();area.reset();
        float step=w/Math.max(1,slots-1);
        int offset=slots-n;
        for(int i=0;i<slots;i++){
            long val=i<offset?0:data[i-offset];
            float ratio=Math.min(1f,val/(float)max);
            float x=i*step;
            float y=bottom-ratio*span*.88f;
            if(i==0){
                stroke.moveTo(x,y);
                area.moveTo(x,bottom);
                area.lineTo(x,y);
            }else{
                stroke.lineTo(x,y);
                area.lineTo(x,y);
            }
        }
        area.lineTo(w,bottom);
        area.close();
    }
}
