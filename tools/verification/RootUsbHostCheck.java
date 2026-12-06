import io.github.gcbond.openhc.platform.usb.*;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import kotlin.Unit;

/** 无 Android 设备、无 JUnit 依赖的 root USB 核心回归；使用已编译的 platform 类。 */
public final class RootUsbHostCheck {
    private static int checks;
    private static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
        checks++;
    }
    private interface Throwing { void run() throws Exception; }
    private static void rejected(Throwing operation, String name) throws Exception {
        try { operation.run(); } catch (IllegalArgumentException | IOException e) { checks++; return; }
        throw new AssertionError("accepted: " + name);
    }
    private static byte[] hex(String text) {
        String[] parts = text.trim().split("\\s+");
        byte[] result = new byte[parts.length];
        for (int i=0;i<parts.length;i++) result[i]=(byte)Integer.parseInt(parts[i],16);
        return result;
    }
    private static File fixture(File root, String device, String name, String value) throws IOException {
        File directory=new File(root,device.replace(':','_')); directory.mkdirs();
        File file=new File(directory,name);
        try(FileWriter writer=new FileWriter(file)) { writer.write(value); }
        return file;
    }
    // Windows 文件名不能包含冒号；仅为 Linux sysfs fixture 提供名称映射。
    private static final class SysfsFile extends File {
        SysfsFile(File actual) { super(actual.getPath()); }
        @Override public String getName() { return super.getName().replace('_', ':'); }
        @Override public File[] listFiles() {
            File[] files=super.listFiles();
            if(files==null) return null;
            return Arrays.stream(files).map(SysfsFile::new).toArray(File[]::new);
        }
    }
    private static RootCommand process(String mode) {
        return RootCommand.Companion.start(Arrays.asList(
            new File(System.getProperty("java.home"), "bin/java").getPath(), "-cp",
            System.getProperty("java.class.path"), RootUsbHostCheck.class.getName(), mode), line -> Unit.INSTANCE);
    }
    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            if (args[0].equals("id")) { System.out.println("uid=0(root) gid=0(root)"); return; }
            if (args[0].equals("denied")) { System.err.println("Permission denied"); System.exit(1); }
            if (args[0].equals("sleep")) { Thread.sleep(30000); return; }
            if (args[0].equals("flood")) { for(int i=0;i<20000;i++) System.out.println("bounded-output-"+i); return; }
        }
        byte[] raw = hex("12 01 00 02 ef 02 01 40 d1 12 7e 10 00 01 01 02 03 01 " +
            "09 02 39 00 02 01 00 80 32 09 04 00 00 01 02 0d 00 00 07 05 81 03 10 00 09 " +
            "09 04 01 00 00 0a 00 00 00 09 04 01 07 02 0a 00 00 00 07 05 83 02 00 02 00 07 05 02 02 00 02 00");
        RootUsbDescriptors parsed = RootUsbDescriptors.Companion.parse(raw, 1);
        NcmInterfaces ncm = NcmInterfaces.Companion.select(parsed.description());
        check(parsed.getVendor()==0x12d1 && parsed.getProduct()==0x107e, "phone identity");
        check(ncm!=null && ncm.getDataActive().getAlternateSetting()==7, "actual alternate setting, not ordinal");
        check(ncm.getDataActive().getIndex()==2 && ncm.getDataIdle().getAlternateSetting()==0, "interface ordering");
        check(ncm.getBulkIn().getAddress()==0x83 && ncm.getBulkOut().getAddress()==2, "bulk endpoints");
        rejected(() -> RootUsbDescriptors.Companion.parse(raw, 2), "wrong configuration");
        rejected(() -> RootUsbDescriptors.Companion.parse(Arrays.copyOf(raw,raw.length-1),1), "truncated configuration");
        byte[] zero=raw.clone(); zero[27]=0;
        rejected(() -> RootUsbDescriptors.Companion.parse(zero,1), "zero descriptor length");
        byte[] count=raw.clone(); count[31]=2;
        rejected(() -> RootUsbDescriptors.Companion.parse(count,1), "endpoint count mismatch");
        byte[] dup=raw.clone(); dup[55]=0;
        rejected(() -> RootUsbDescriptors.Companion.parse(dup,1), "duplicate interface alternate");
        Method validate=Class.forName("io.github.gcbond.openhc.root.RootUsbHelper")
            .getDeclaredMethod("validate",byte[].class,int.class,int.class);
        validate.setAccessible(true);
        validate.invoke(null,raw,0x12d1,0x107e); checks++;
        try { validate.invoke(null,raw,0x12d1,0x1234); throw new AssertionError("helper identity check"); }
        catch(InvocationTargetException e) { check(e.getCause() instanceof IOException,"helper rejects changed identity"); }
        Object companion=RootUsbAccess.Companion;
        Method scan=companion.getClass().getDeclaredMethod("candidates", File.class);
        scan.setAccessible(true);
        File sysfs=java.nio.file.Files.createTempDirectory("openhc-sysfs-").toFile();
        try {
            fixture(sysfs,"2-1","idVendor","12d1"); fixture(sysfs,"2-1","idProduct","107e");
            fixture(sysfs,"2-1","busnum","2"); fixture(sysfs,"2-1","devnum","4");
            fixture(sysfs,"2-1","bConfigurationValue","1");
            fixture(sysfs,"2-1/2-1:1.0","bInterfaceClass","02");
            fixture(sysfs,"2-1/2-1:1.0","bInterfaceSubClass","0d");
            fixture(sysfs,"2-1/2-1:1.1","bInterfaceClass","0a");
            List<?> candidates=(List<?>)scan.invoke(companion,new SysfsFile(sysfs));
            check(candidates.size()==1,"sysfs detects hidden NCM");
            Method node=candidates.get(0).getClass().getMethod("getNode");
            check(node.invoke(candidates.get(0)).equals("/dev/bus/usb/002/004"),"strict node from bus/devnum");
            fixture(sysfs,"2-1","idVendor","2c7c");
            check(((List<?>)scan.invoke(companion,new SysfsFile(sysfs))).isEmpty(),"ignores built-in modem");
            fixture(sysfs,"2-1","idVendor","339b");
            check(((List<?>)scan.invoke(companion,new SysfsFile(sysfs))).size()==1,"supports Honor vendor");
            fixture(sysfs,"2-1/2-1:1.0","bInterfaceSubClass","06");
            check(((List<?>)scan.invoke(companion,new SysfsFile(sysfs))).isEmpty(),"requires NCM subclass");
            fixture(sysfs,"2-1/2-1:1.0","bInterfaceSubClass","0d");
            fixture(sysfs,"2-1","devnum","1000");
            check(((List<?>)scan.invoke(companion,new SysfsFile(sysfs))).isEmpty(),"rejects invalid USB node number");
        } finally {
            try(java.util.stream.Stream<java.nio.file.Path> paths=java.nio.file.Files.walk(sysfs.toPath())) {
                paths.sorted(Comparator.reverseOrder()).forEach(path->{try{java.nio.file.Files.delete(path);}catch(IOException e){throw new UncheckedIOException(e);}});
            }
        }
        check(RootCommand.Companion.isRootIdentity(0,"uid=0(root) gid=0(root)"),"root identity");
        check(!RootCommand.Companion.isRootIdentity(1,"uid=0(root)"),"exit status required");
        check(!RootCommand.Companion.isRootIdentity(0,"uid=10043(app) euid=0"),"nonroot rejected");
        check(!RootCommand.Companion.isRootIdentity(0,"uid=00"),"invalid identity rejected");
        check(RootCommand.Companion.quote("a'b $c").equals("'a'\\''b $c'"),"shell argument quoting");
        RootCommand command=process("id");
        try { check(RootCommand.Companion.isRootIdentity(command.await(5000,()->false),command.output()),"real process output drained"); }
        finally { command.close(); }
        command=process("denied");
        try { check(command.await(5000,()->false)==1 && command.output().contains("Permission denied"),"denial output and exit"); }
        finally { command.close(); }
        final RootCommand timeout=process("sleep"); long start=System.nanoTime();
        try { rejected(()->timeout.await(100,()->false),"timeout"); }
        finally { timeout.close(); }
        check((System.nanoTime()-start)/1000000<2000,"bounded timeout");
        final RootCommand cancel=process("sleep"); start=System.nanoTime();
        try { rejected(()->cancel.await(30000,()->true),"cancellation"); }
        finally { cancel.close(); }
        check((System.nanoTime()-start)/1000000<1000,"prompt cancellation");
        command=process("flood");
        try { check(command.await(10000,()->false)==0 && command.output().length()==8192,"bounded output, drains without deadlock"); }
        finally { command.close(); }
        System.out.println("PASS root USB host checks="+checks);
    }
}
