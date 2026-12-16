package net.droidlan;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

public final class RootPipeTest {
    public static void main(String[] args)throws Exception{
        Process stalled=new ProcessBuilder("sleep","15").start();
        try{
            Thread writer=new Thread(()->{
                try{stalled.getOutputStream().write(new byte[2<<20]);}
                catch(IOException expected){} // broken pipe after timeout
            });
            writer.start();
            Thread.sleep(150);
            if(!writer.isAlive())throw new AssertionError("write did not block");
            long before=System.nanoTime();
            RootPipe.disconnect(stalled);
            if(System.nanoTime()-before>TimeUnit.SECONDS.toNanos(1))throw new AssertionError("cancel blocked");
            if(!stalled.waitFor(11,TimeUnit.SECONDS))throw new AssertionError("timeout failed");
            writer.join(1000);
            if(writer.isAlive())throw new AssertionError("writer stuck");
        }finally{stalled.destroyForcibly();}
        Process next=new ProcessBuilder("cat").start();
        RootPipe.disconnect(next);
        if(!next.waitFor(2,TimeUnit.SECONDS)||next.exitValue()!=0)throw new AssertionError("normal EOF");
        System.out.println("RootPipeTest passed");
    }
}
