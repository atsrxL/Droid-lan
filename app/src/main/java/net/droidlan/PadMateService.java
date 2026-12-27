package net.droidlan;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.RemoteException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import net.droidlan.ipc.PadMateProtocol;
import static net.droidlan.ipc.PadMateProtocol.*;

/** Only this facade is exported. No caller can select a tunnel, supply shell input or stop a user AP. */
public final class PadMateService extends Service {
    private static final String ALLOW="allowPadMate";
    private final Handler main=new Handler(Looper.getMainLooper());
    private boolean destroyed;

    static boolean allowed(Context app){return Profile.index(app).getBoolean(ALLOW,false);}
    static boolean setAllowed(Context app,boolean allow){
        if(!Profile.index(app).edit().putBoolean(ALLOW,allow).commit()){
            Profile.index(app).edit().putBoolean(ALLOW,false).apply();
            allow=false;
        }
        if(!allow)PadMateSession.revoke();
        return allow;
    }
    static boolean trusted(PackageManager pm,int uid){
        try{
            String[] names=pm.getPackagesForUid(uid);
            return names!=null&&names.length==1&&SERVER.equals(names[0])
                    &&pm.getPackageUid(SERVER,0)==uid
                    &&pm.checkSignatures(Process.myUid(),uid)==PackageManager.SIGNATURE_MATCH;
        }catch(PackageManager.NameNotFoundException|RuntimeException unavailable){return false;}
    }
    private final Endpoint endpoint=new PadMateProtocol.Endpoint(){
        @Override protected Result handle(int uid,int op,String id,int band,IBinder listener) throws RemoteException {
            // Capture and validate Binder identity before posting to our main thread.
            if(!trusted(getPackageManager(),uid))throw new SecurityException("PadMate only");
            FutureTask<Result> task=new FutureTask<>(()->{
                if(destroyed)throw new IllegalStateException();
                return PadMateSession.handle(getApplicationContext(),op,id,band,listener);
            });
            if(Looper.myLooper()==main.getLooper())task.run();
            else main.post(task);
            try{return task.get(2500,TimeUnit.MILLISECONDS);}
            catch(Exception unavailable){
                task.cancel(false);
                if(unavailable instanceof InterruptedException)Thread.currentThread().interrupt();
                throw new RemoteException("Bridge unavailable");
            }
        }
    };
    @Override public IBinder onBind(Intent intent){return endpoint;}
    @Override public boolean onUnbind(Intent intent){
        PadMateSession.detached();
        return false;
    }
    @Override public void onDestroy(){destroyed=true;super.onDestroy();}
}
