package net.droidlan;

import android.net.DnsResolver;
import android.os.CancellationSignal;
import java.net.*;
import java.util.List;
import java.util.concurrent.*;

interface EndpointResolver {
    String resolve(Profile config,String network,String stale,CancellationSignal cancel)throws Exception;

    static String choose(List<InetAddress> addresses,Profile config,String network,String stale)throws UnknownHostException{
        String fallback=null;
        for(InetAddress address:addresses){
            String ip=address.getHostAddress();
            if(!(address instanceof Inet4Address)||!config.usableEndpoint(ip,network))continue;
            if(!ip.equals(stale))return ip;
            fallback=ip;
        }
        if(fallback!=null)return fallback;
        throw new UnknownHostException();
    }

    static String lookup(Profile config,String network,String stale,CancellationSignal cancel)throws Exception{
        CompletableFuture<List<InetAddress>> answer=new CompletableFuture<>();
        CancellationSignal query=new CancellationSignal();
        cancel.setOnCancelListener(()->{answer.cancel(false);query.cancel();});
        try{
            DnsResolver.getInstance().query(null,config.v[0],DnsResolver.TYPE_A,DnsResolver.FLAG_NO_CACHE_LOOKUP,
                    Runnable::run,query,new DnsResolver.Callback<List<InetAddress>>(){
                public void onAnswer(List<InetAddress> addresses,int code){answer.complete(addresses);}
                public void onError(DnsResolver.DnsException e){answer.completeExceptionally(e);}
            });
            return choose(answer.get(8,TimeUnit.SECONDS),config,network,stale);
        }finally{query.cancel();}
    }
}
