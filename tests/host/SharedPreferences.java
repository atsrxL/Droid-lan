package android.content;
import java.util.*;
public final class SharedPreferences {
    private final Map<String,Object> rows=new HashMap<>();
    public Map<String,?> getAll(){return new HashMap<>(rows);}
    public String getString(String k,String fallback){return (String)rows.getOrDefault(k,fallback);}
    public boolean getBoolean(String k,boolean fallback){return (Boolean)rows.getOrDefault(k,fallback);}
    public Editor edit(){return new Editor();}
    public final class Editor {
        private final Map<String,Object> updates=new HashMap<>();
        private final Set<String> removed=new HashSet<>();
        private boolean clear;
        public Editor remove(String k){removed.add(k);return this;}
        public void apply(){commit();}
        public Editor clear(){clear=true;return this;}
        public Editor putString(String k,String v){updates.put(k,v);return this;}
        public Editor putBoolean(String k,boolean v){updates.put(k,v);return this;}
        public Editor putInt(String k,int v){updates.put(k,v);return this;}
        public boolean commit(){if(clear)rows.clear();rows.keySet().removeAll(removed);rows.putAll(updates);return true;}
    }
}
