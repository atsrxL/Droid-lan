package net.droidlan.ipc;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * Shared verbatim by the Droid LAN app and the PadMate phone app. No intents,
 * Bundles or broadcast replies carry credentials. Version the descriptor for
 * incompatible changes. Callbacks are hints only, never a source of state.
 */
public final class PadMateProtocol {
    private PadMateProtocol() {}
    public static final String SERVER="cc.atsx.blehotspot.server", HOST="net.droidlan";
    public static final String SERVICE=HOST+".PadMateService";
    private static final String API=HOST+".IPadMate.v1", EVENT=API+".Changed";
    public static final int REQUEST=IBinder.FIRST_CALL_TRANSACTION, STATUS=REQUEST+1, STOP=REQUEST+2;
    public static final int IDLE=0, PENDING=1, READY=2, FAILED=3, STOPPING=4;

    public static final class Result {
        public final int state,clients,security;
        public final long bytes,lastLeft;
        public final String error,name,password;
        public Result(int state,String error){
            this(state,error,-1,-1,0,"","",0);
        }
        public Result(int state,String error,int clients,long bytes,long lastLeft,String name,String password,int security){
            this.state=state;this.error=error;this.clients=clients;this.bytes=bytes;this.lastLeft=lastLeft;
            this.name=name;this.password=password;this.security=security;
        }
        private void write(Parcel out){
            out.writeInt(state);out.writeString(error);
            if(state==READY){
                out.writeInt(clients);out.writeLong(bytes);out.writeLong(lastLeft);
                out.writeString(name);out.writeString(password);out.writeInt(security);
            }
        }
    }
    public static Result call(IBinder remote,int op,String id,int band,IBinder listener) throws RemoteException {
        Parcel in=Parcel.obtain(),out=Parcel.obtain();
        try{
            in.writeInterfaceToken(API);
            in.writeString(id);in.writeInt(band);in.writeStrongBinder(listener);
            if(!remote.transact(op,in,out,0))throw new RemoteException("Incompatible bridge");
            out.readException();
            int state=out.readInt();
            String error=out.readString();
            Result result=state==READY?new Result(state,error,out.readInt(),out.readLong(),out.readLong(),
                    out.readString(),out.readString(),out.readInt()):new Result(state,error);
            if(out.dataAvail()!=0||state<IDLE||state>STOPPING||error==null)throw new RemoteException("Invalid bridge reply");
            return result;
        }finally{out.recycle();in.recycle();}
    }
    public abstract static class Endpoint extends Binder {
        protected abstract Result handle(int uid,int op,String id,int band,IBinder listener) throws RemoteException;
        @Override protected boolean onTransact(int op,Parcel in,Parcel out,int flags) throws RemoteException {
            if(op<REQUEST||op>STOP)return super.onTransact(op,in,out,flags);
            in.enforceInterface(API);
            if(out==null||(flags&IBinder.FLAG_ONEWAY)!=0)return false;
            String id=in.readString();
            int band=in.readInt();
            IBinder listener=in.readStrongBinder();
            if(in.dataAvail()!=0||listener==null||id==null||!id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                    ||band<0||band>2)throw new IllegalArgumentException("Invalid bridge request");
            Result result=handle(Binder.getCallingUid(),op,id,band,listener);
            out.writeNoException();
            result.write(out);
            return true;
        }
    }
    public static IBinder listener(Runnable changed){
        return new Binder(){
            @Override protected boolean onTransact(int op,Parcel in,Parcel out,int flags) throws RemoteException {
                if(op!=FIRST_CALL_TRANSACTION)return super.onTransact(op,in,out,flags);
                in.enforceInterface(EVENT);
                changed.run();
                return true;
            }
        };
    }
    public static void changed(IBinder listener) throws RemoteException {
        Parcel signal=Parcel.obtain();
        try{
            signal.writeInterfaceToken(EVENT);
            listener.transact(IBinder.FIRST_CALL_TRANSACTION,signal,null,IBinder.FLAG_ONEWAY);
        }finally{signal.recycle();}
    }
}
