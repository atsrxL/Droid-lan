package net.droidlan;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.net.Uri;
import java.io.*;
import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public class AppUpdateTest {
    private static final String SHA="sha256:afe496380e54288c3b73bf1c0d5adf952fa5d11b5fa2b03a008c1a4608e9d4b1";
    private JSONObject asset(String v)throws JSONException{
        String name="DroidLAN-"+v+".apk";
        return new JSONObject().put("name",name).put("size",4778127).put("digest",SHA)
            .put("state","uploaded").put("browser_download_url",AppUpdate.RELEASES+"/download/v"+v+"/"+name);
    }
    private JSONObject release(String v)throws JSONException{
        return new JSONObject().put("draft",false).put("published_at","2026-12-16T04:45:02Z")
            .put("prerelease",v.endsWith("experimental")).put("tag_name","v"+v)
            .put("assets",new JSONArray().put(asset(v)));
    }
    @Test public void newestPublishedApkIncludingPreviews()throws Exception{
        JSONArray list=new JSONArray().put(release("0.9.7-experimental")).put(release("0.9.10-experimental"))
            .put(release("1.0.0").put("draft",true)).put(release("0.9.12").put("assets",new JSONArray()));
        assertEquals("0.9.10-experimental",AppUpdate.latest(list,"0.9.9-experimental").version);
        assertNull(AppUpdate.latest(list,"0.9.10-experimental"));
        list.put(release("0.9.10"));
        assertEquals("0.9.10",AppUpdate.latest(list,"0.9.10-experimental").version);
        assertNull(AppUpdate.latest(list,"0.10.0-experimental"));
    }
    @Test public void rejectRedirectedOrDamagedAssets()throws Exception{
        JSONObject release=release("1.0.0"),asset=release.getJSONArray("assets").getJSONObject(0);
        JSONArray list=new JSONArray().put(release);
        String url=asset.getString("browser_download_url");
        asset.put("browser_download_url",url.replace("atsrxL","another"));
        assertNull(AppUpdate.latest(list,"0.9.11-experimental"));
        asset.put("browser_download_url",url).put("digest","sha256:bad");
        assertThrows(IOException.class,()->AppUpdate.latest(list,"0.9.11-experimental"));
        asset.put("digest",SHA).put("size",Integer.MAX_VALUE);
        assertThrows(IOException.class,()->AppUpdate.latest(list,"0.9.11-experimental"));
    }
    @Test public void staleCachedUpdateIsDiscardedBeforeVerification()throws Exception{
        Context app=RuntimeEnvironment.getApplication();
        File f=AppUpdate.file(app);
        try(FileOutputStream out=new FileOutputStream(f)){out.write(0);}
        app.getSharedPreferences("updates",0).edit().putString("verified","0.9.10-experimental "+SHA).commit();
        assertNull(AppUpdate.cached(app));
        assertFalse(f.exists());
    }
    @Test public void cachedUpdateRequiresExactDigestAndSigner()throws Exception{
        Context app=RuntimeEnvironment.getApplication();
        File f=AppUpdate.file(app);
        try(FileOutputStream out=new FileOutputStream(f)){out.write("abc".getBytes("UTF-8"));}
        String hash=AppUpdate.sha256(f);
        assertEquals("sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",hash);
        // Use a future release so the cache reaches the digest check after version bumps.
        int major=Integer.parseInt(AppUpdate.version(app).split("[.]")[0]);
        String next=(major+1)+".0.0";
        app.getSharedPreferences("updates",0).edit().putString("verified",next+" "+SHA).commit();
        assertThrows(IOException.class,()->AppUpdate.cached(app));
        assertFalse(f.exists());
        PackageInfo p=new PackageInfo();p.packageName="net.droidlan";p.setLongVersionCode(26);
        PackageInfo q=new PackageInfo();q.packageName="net.droidlan";q.versionName="1.0.0";q.setLongVersionCode(27);
        assertFalse(AppUpdate.compatible(p,q,"1.0.0"));
        q.packageName="other";
        assertFalse(AppUpdate.compatible(p,q,"1.0.0"));
        q.packageName="net.droidlan";q.setLongVersionCode(25);
        assertFalse(AppUpdate.compatible(p,q,"1.0.0"));
    }
    @Test public void onlyReadOneApk()throws Exception{
        UpdateProvider p=new UpdateProvider();
        assertEquals(UpdateProvider.MIME,p.getType(UpdateProvider.APK));
        assertThrows(FileNotFoundException.class,()->p.openFile(Uri.withAppendedPath(UpdateProvider.APK,"other"),"r"));
        assertThrows(FileNotFoundException.class,()->p.openFile(UpdateProvider.APK,"rw"));
    }
}
