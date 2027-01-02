import java.lang.reflect.Method;
import java.util.Arrays;
import io.github.gcbond.openhc.root.NissanVoiceGate;

public final class NissanKeysHostCheck {
    public static void main(String[] args) throws Exception {
        Method parse=Class.forName("io.github.gcbond.openhc.root.RootNissanKeys").getDeclaredMethod("parseEvent",String.class,int.class);
        parse.setAccessible(true);
        int checks=0;
        for(int code=26;code<=27;code++)for(int action=1;action<=4;action++){
            String line="12-06 14:00:00.001   123   456 I NTDA 180411: HmiManager inputEventEx keyCode "+code+" action "+action;
            if(!Arrays.equals(new int[]{code,action},(int[])parse.invoke(null,line,123)))throw new AssertionError(line);
            if(parse.invoke(null,line,999)!=null)throw new AssertionError("other PID accepted");
            checks+=2;
        }
        for(String message:new String[]{"keyCode 32 action 4","keyCode 33 action 1","keyCode 44 action 1","keyCode 28 action 4","keyCode 26 action 5","keyCode 26 action 4 extra","keyCode 87 action 1"}){
            if(parse.invoke(null,"12-06 14:00:00.001 123 456 I NTDA 180411: HmiManager inputEventEx "+message,123)!=null)
                throw new AssertionError(message);
            checks++;
        }
        String down = "01-02 10:26:53.140   698   858 I NTDA 180411: HmiManager inputEventEx keyCode 32 action 4";
        String up = down.replace(".140", ".240").replace("action 4","action 1");
        String vr = "01-02 10:26:53.250  1064  1128 D VoiceAdapter_log: startVR";
        NissanVoiceGate gate = new NissanVoiceGate(698);
        if (gate.accept(down,-1) || gate.accept(up,-1) || !gate.accept(vr,1064) || gate.accept(vr,1064))
            throw new AssertionError("expected exactly one confirmed voice request");
        for (String[] lines : new String[][] {
            {vr}, {up,vr}, {down,vr}, {down,up}, {down,up,vr.replace(".250",".700")},
            {down,up,vr.replace("1064","999")}, {down.replace("698","699"),up,vr},
            {down,up.replace("action 1","action 2"),vr},
            {down,down.replace("action 4","action 3"),up,vr},
            {down.replace("32","33"),up.replace("32","33"),vr},
            {down,up,vr+" extra"}, {down,up,vr.replace("startVR","isVrStarted")},
            {down,up,vr.replace("53.250","52.250")}
        }) {
            gate = new NissanVoiceGate(698);
            for (String line : lines) if (gate.accept(line,1064)) throw new AssertionError(line);
            checks++;
        }
        System.out.println("PASS NISSAN_KEY_FILTER checks="+(checks+1));
    }
}
