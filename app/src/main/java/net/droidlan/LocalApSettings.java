package net.droidlan;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;
import static net.droidlan.LocalApService.Config;

/** One device-local form, separate from tunnel profiles and their exports. */
final class LocalApSettings {
    private static final String STORE="local-ap.v1";
    private static final byte[] PURPOSE=("net.droidlan."+STORE).getBytes(StandardCharsets.UTF_8);
    final Config config;
    final boolean autoBridge;

    LocalApSettings(Config config,boolean autoBridge){
        this.config=config;this.autoBridge=autoBridge;
    }

    static SharedPreferences prefs(Context context){
        return context.getSharedPreferences(STORE,Context.MODE_PRIVATE);
    }

    void save(SharedPreferences prefs)throws Exception{
        if(!config.problem().isEmpty())throw new IllegalArgumentException("hotspot");
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,DeviceKey.aes());
        cipher.updateAAD(PURPOSE);
        byte[] plain=new JSONObject().put("name",config.name).put("password",config.password)
                .put("band",config.band).put("autoBridge",autoBridge).toString().getBytes(StandardCharsets.UTF_8);
        try{
            replace(prefs,Profile.b64(cipher.getIV()),Profile.b64(cipher.doFinal(plain)));
        }finally{Arrays.fill(plain,(byte)0);}
    }

    static void forget(SharedPreferences prefs)throws IOException{
        replace(prefs,null,null);
    }

    private static void replace(SharedPreferences prefs,String iv,String data)throws IOException{
        String oldIv=prefs.getString("iv",null),oldData=prefs.getString("data",null);
        if(!prefs.edit().putString("iv",iv).putString("data",data).commit()){
            prefs.edit().putString("iv",oldIv).putString("data",oldData).commit();
            throw new IOException("hotspot settings");
        }
    }

    static LocalApSettings load(SharedPreferences prefs)throws Exception{
        String data=prefs.getString("data",null);
        if(data==null)return null;
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,DeviceKey.aes(),new GCMParameterSpec(128,Profile.decode(prefs.getString("iv",""))));
        cipher.updateAAD(PURPOSE);
        byte[] plain=cipher.doFinal(Profile.decode(data));
        try{
            JSONObject record=new JSONObject(new String(plain,StandardCharsets.UTF_8));
            Config config=new Config(record.getString("name"),record.getString("password"),record.getInt("band"));
            if(!config.problem().isEmpty())throw new IOException("hotspot settings");
            return new LocalApSettings(config,record.optBoolean("autoBridge",true));
        }finally{Arrays.fill(plain,(byte)0);}
    }
}
