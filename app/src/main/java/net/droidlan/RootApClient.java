package net.droidlan;

import android.os.Handler;
import android.os.Looper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.BiConsumer;

/** The pipe is the lifetime of this request. No credentials in argv or environment. */
final class RootApClient implements Runnable {
    private static final String COMMAND="IFS= read -r apk || exit 1\n"
            +"export CLASSPATH=\"$apk\"\n"
            +"exec /system/bin/app_process /system/bin --nice-name=droidlan-ap net.droidlan.RootAp";
    private final String apk;
    private final LocalApService.Config config;
    private final BiConsumer<String,String> started;
    private final Consumer<String> finished;
    private final Handler main=new Handler(Looper.getMainLooper());
    private volatile boolean cancelled;
    private volatile Process child;

    RootApClient(String apk,LocalApService.Config config,BiConsumer<String,String> started,Consumer<String> finished){
        this.apk=apk;this.config=config;this.started=started;this.finished=finished;
    }
    void stop(){
        cancelled=true;
        Process p=child;
        if(p!=null)RootPipe.disconnect(p);
    }
    private static void closePipe(Process p){
        try{p.getOutputStream().close();}catch(IOException ignored){}
    }
    @Override public void run(){
        String result="无法取得 Root 权限，请检查 Droid LAN 的 Root 授权。";
        try{
            if(cancelled)return;
            Process p=child=new ProcessBuilder("su","-c",COMMAND).redirectError(ProcessBuilder.Redirect.to(new File("/dev/null"))).start();
            try(BufferedReader input=new BufferedReader(new InputStreamReader(p.getInputStream(),StandardCharsets.UTF_8))){
                if(cancelled)return;
                OutputStream pipe=p.getOutputStream();
                pipe.write((apk+"\n").getBytes(StandardCharsets.UTF_8));pipe.flush();
                if("ROOT".equals(input.readLine())&&!cancelled){
                    result="Root 热点进程已退出，请检查系统兼容性。";
                    pipe.write((config.band+"\n"+config.name+"\n"+config.password+"\n").getBytes(StandardCharsets.UTF_8));pipe.flush();
                    String line=input.readLine();
                    if(line!=null&&line.matches("READY WPA2(/WPA3)? [1-9][0-9]*:[1-9][0-9]*")){
                        String[] ready=line.split(" ");
                        main.post(()->{if(!cancelled)started.accept(ready[1],ready[2]);});
                        line=input.readLine();
                    }
                    if(line!=null)result=reason(line);
                }
            }finally{
                closePipe(p);
                if(!p.waitFor(3,TimeUnit.SECONDS))p.destroy();
                child=null;
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();}
        catch(IOException|RuntimeException ignored){}
        String message=result;
        main.post(()->{if(!cancelled)finished.accept(message);});
    }
    static String reason(String code){
        switch(code){
            case "RADIO":return "热点频段、可见性或加密方式不符，已停止。";
            case "CREDENTIALS":return "Root 未能保留指定的热点名称和密码，已停止。";
            case "IDENTITY":return "无法确认 Root 热点进程身份，已停止。";
            case "STOPPED":return "系统已停止专用热点。";
            case "DENIED":return "系统拒绝了 Root 热点请求，请检查授权。";
            case "INVALID":return "热点名称、密码或频段无效。";
            default:
                if(code.matches("FAILED [0-9]{1,3}"))return LocalApService.reason(Integer.parseInt(code.substring(7)));
                return "当前系统无法通过 Root 创建专用热点，请检查系统兼容性。";
        }
    }
}
