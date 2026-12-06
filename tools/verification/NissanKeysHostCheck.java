import java.lang.reflect.Method;
import java.util.Arrays;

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
        for(String message:new String[]{"keyCode 28 action 4","keyCode 26 action 5","keyCode 26 action 4 extra","keyCode 87 action 1"}){
            if(parse.invoke(null,"12-06 14:00:00.001 123 456 I NTDA 180411: HmiManager inputEventEx "+message,123)!=null)
                throw new AssertionError(message);
            checks++;
        }
        System.out.println("PASS NISSAN_KEY_FILTER checks="+checks);
    }
}
