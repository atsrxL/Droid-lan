package android.content;
import java.util.*;
public final class Context {
    public android.content.pm.PackageManager getPackageManager(){return new android.content.pm.PackageManager();}
    public static final int MODE_PRIVATE=0;
    private final Map<String,SharedPreferences> files=new HashMap<>();
    public SharedPreferences getSharedPreferences(String name,int mode){
        return files.computeIfAbsent(name,x->new SharedPreferences());
    }
}
