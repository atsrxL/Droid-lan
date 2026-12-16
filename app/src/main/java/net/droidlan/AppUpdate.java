package net.droidlan;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import java.io.*;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Public release channel, including the project's experimental APKs. */
final class AppUpdate {
    static final String RELEASES="https://github.com/atsrxL/Droid-lan/releases";
    static final String API="https://api.github.com/repos/atsrxL/Droid-lan/releases?per_page=20";
    private static final int MAX_APK=64*1024*1024;
    private static final int SIGNING=PackageManager.GET_SIGNING_CERTIFICATES;
    final String version,url,digest;
    final long size;

    private AppUpdate(String version,String digest,long size){
        this.version=version;this.digest=digest;this.size=size;
        url=RELEASES+"/download/v"+version+"/DroidLAN-"+version+".apk";
    }
    private static PackageInfo installed(Context app){
        try{return app.getPackageManager().getPackageInfo(app.getPackageName(),SIGNING);}
        catch(PackageManager.NameNotFoundException impossible){throw new IllegalStateException(impossible);}
    }
    static String version(Context app){return installed(app).versionName;}

    // Stable sorts after experimental for the same numeric release.
    static long order(String version){
        if(version==null||!version.matches("[0-9]{1,5}([.][0-9]{1,5}){2}(-experimental)?"))return -1;
        long n=0;
        for(String part:version.split("-")[0].split("[.]"))n=n*100000+Long.parseLong(part);
        return n*2+(version.endsWith("-experimental")?0:1);
    }
    static AppUpdate latest(JSONArray releases,String current)throws IOException{
        long best=order(current);
        if(best<0)throw new IOException("无法识别本机版本");
        AppUpdate found=null;
        for(int i=0;i<releases.length();i++){
            JSONObject release=releases.optJSONObject(i);
            if(release==null||release.optBoolean("draft",true)||release.isNull("published_at"))continue;
            String tag=release.optString("tag_name");
            if(!tag.startsWith("v"))continue;
            String v=tag.substring(1);
            long rank=order(v);
            JSONArray assets=release.optJSONArray("assets");
            if(rank<=best||assets==null)continue;
            for(int j=0;j<assets.length();j++){
                JSONObject asset=assets.optJSONObject(j);
                if(asset==null||!"uploaded".equals(asset.optString("state")))continue;
                AppUpdate apk=new AppUpdate(v,asset.optString("digest"),asset.optLong("size"));
                if(!apk.url.equals(asset.optString("browser_download_url"))||
                   !("DroidLAN-"+v+".apk").equals(asset.optString("name")))continue;
                if(apk.size<=0||apk.size>MAX_APK||!apk.digest.matches("sha256:[a-f0-9]{64}"))
                    throw new IOException("发布包大小或 SHA-256 信息异常");
                best=rank;found=apk;break;
            }
        }
        return found;
    }
    private static void fetch(String url,OutputStream out,long limit)throws IOException{
        HttpsURLConnection c=(HttpsURLConnection)new URL(url).openConnection();
        c.setRequestProperty("User-Agent","DroidLAN-Android");
        c.setConnectTimeout(12000);c.setReadTimeout(20000);c.setUseCaches(false);
        try{
            int status=c.getResponseCode();
            if(status!=200)throw new IOException("GitHub 返回 HTTP "+status+"，请稍后重试");
            try(InputStream in=c.getInputStream()){
                byte[] buf=new byte[32768];int n;
                while((n=in.read(buf))!=-1){
                    limit-=n;
                    if(limit<0)throw new IOException("下载大小超出预期");
                    out.write(buf,0,n);
                }
            }
        }finally{c.disconnect();}
    }
    static AppUpdate check(Context app)throws IOException{
        ByteArrayOutputStream json=new ByteArrayOutputStream();
        fetch(API,json,2*1024*1024);
        try{return latest(new JSONArray(json.toString("UTF-8")),version(app));}
        catch(JSONException e){throw new IOException("无法读取 GitHub 发布列表");}
    }

    static File file(Context app){return new File(app.getCacheDir(),"release.apk");}
    static String sha256(File file)throws IOException{
        MessageDigest d;
        try{d=MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
        try(InputStream in=new FileInputStream(file)){
            byte[] buf=new byte[32768];int n;
            while((n=in.read(buf))!=-1)d.update(buf,0,n);
        }
        StringBuilder hex=new StringBuilder("sha256:");
        for(byte b:d.digest())hex.append(Integer.toHexString((b&255)+256).substring(1));
        return hex.toString();
    }
    static boolean compatible(PackageInfo current,PackageInfo apk,String target){
        if(apk==null||!current.packageName.equals(apk.packageName)||!target.equals(apk.versionName)||
                apk.getLongVersionCode()<=current.getLongVersionCode()||
                apk.signingInfo==null||current.signingInfo==null)return false;
        Signature[] trusted=current.signingInfo.getApkContentsSigners();
        return trusted!=null&&trusted.length!=0&&Arrays.equals(trusted,apk.signingInfo.getApkContentsSigners());
    }
    private void verify(Context app,File f)throws IOException{
        if(f.length()!=size||!digest.equals(sha256(f)))throw new IOException("安装包 SHA-256 或大小不匹配");
        PackageInfo apk=app.getPackageManager().getPackageArchiveInfo(f.getAbsolutePath(),SIGNING);
        if(!compatible(installed(app),apk,version))throw new IOException("安装包的包名、签名或版本不匹配");
    }
    static synchronized AppUpdate cached(Context app)throws IOException{
        File f=file(app);
        if(!f.isFile())return null;
        String[] fields=app.getSharedPreferences("updates",0).getString("verified","").split(" ");
        if(fields.length!=2||order(fields[0])<=order(version(app))){f.delete();return null;}
        AppUpdate apk=new AppUpdate(fields[0],fields[1],f.length());
        try{apk.verify(app,f);return apk;}
        catch(IOException bad){f.delete();throw bad;}
    }
    void download(Context app)throws IOException{
        synchronized(AppUpdate.class){
            File tmp=new File(app.getCacheDir(),"download.apk");
            try{
                try(OutputStream out=new FileOutputStream(tmp)){fetch(url,out,size);}
                verify(app,tmp);
                if(!tmp.renameTo(file(app)))throw new IOException("无法保存安装包");
                app.getSharedPreferences("updates",0).edit().putString("verified",version+" "+digest).apply();
            }finally{tmp.delete();}
        }
    }
}
