package net.droidlan;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/** Closing stdin requests a clean shutdown, even while su is waiting for permission. */
final class RootPipe {
    private RootPipe(){}

    static void disconnect(Process process){
        // A full pipe can leave the writer holding the stream lock. Neither close nor
        // the timeout should depend on the other (or block the Android main thread).
        new Thread(()->{
            try{
                if(!process.waitFor(8,TimeUnit.SECONDS))process.destroy();
            }catch(InterruptedException e){Thread.currentThread().interrupt();}
        },"root-timeout").start();
        new Thread(()->{
            try{process.getOutputStream().close();}catch(IOException ignored){}
        },"root-disconnect").start();
    }
}
