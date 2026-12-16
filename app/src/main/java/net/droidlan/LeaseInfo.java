package net.droidlan;

/** One supervisor snapshot, never inferred from the Wi-Fi link or cached profile. */
final class LeaseInfo {
    static final LeaseInfo EMPTY=new LeaseInfo(new String[]{"","",""});
    final String address,subnet,gateway,dns,mask;
    LeaseInfo(String[] data){
        address=data[1];subnet=data[2];
        gateway=field(data,3);
        dns=field(data,4).replace(",", "\n");
        mask=field(data,5);
    }
    private static String field(String[] data,int i){
        return i>=data.length||data[i].equals("-")||data[i].isEmpty()?"未提供":data[i];
    }
}
