package android.content.pm;
public final class PackageManager {
    public static final String FEATURE_TELEPHONY_DATA="android.hardware.telephony.data";
    public boolean hasSystemFeature(String name){return FEATURE_TELEPHONY_DATA.equals(name);}
}
