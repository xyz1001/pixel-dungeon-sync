package io.github.xyz1001.pdsync.bridge;

import io.github.xyz1001.pdsync.android.SaveArchiveCodec;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.zip.*;

public final class ArchiveInteropTests {
    static int count;
    interface Checked {void run() throws Exception;}
    static void check(boolean yes,String message) {count++;if(!yes)throw new AssertionError(message);}
    static void denied(Checked work,String message)throws Exception {count++;try{work.run();}catch(IOException expected){return;}throw new AssertionError("Expected rejection: "+message);}
    static Path dir(Path root,String name)throws IOException{return Files.createDirectory(root.resolve(name));}
    static byte[] emptyZip(){return new byte[]{0x50,0x4b,0x05,0x06,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0};}
    static byte[] zip(String... names)throws IOException{if(names.length==0)return emptyZip();ByteArrayOutputStream bytes=new ByteArrayOutputStream();try(ZipOutputStream out=new ZipOutputStream(bytes)){for(String n:names){out.putNextEntry(new ZipEntry(n));out.write(n.getBytes());out.closeEntry();}}return bytes.toByteArray();}
    public static void main(String[] args)throws Exception{
        Path base=Files.createTempDirectory("pdsync-archive-interop-"),local=dir(base,"local"),game=dir(local,"game1");
        Files.write(game.resolve("game.dat"),new byte[]{0,1,2,3}); Files.writeString(game.resolve("level1.dat"),"level-fixture"); Files.writeString(local.resolve("rankings.dat"),"global-fixture");
        Files.writeString(local.resolve(".设置 文件"),"opaque"); dir(local,"空");
        SaveDirectoryPolicy.Content policy=SaveDirectoryPolicy.content(local.toFile());
        check(policy.transferable() && policy.includedEntries==4 && policy.excludedEntries==0,"all ordinary children are included");
        Path unsafeRoot=dir(base,"unsafe-root");Files.createSymbolicLink(unsafeRoot.resolve("link"),local);
        denied(()->SaveDirectoryPolicy.content(unsafeRoot.toFile()),"links rejected by root policy");
        File archive=base.resolve("restore.zip").toFile(); SaveArchiveCodec.writeRestoreArchive(local,archive);
        Path helper=dir(base,"helper");SaveArchive.Inventory extracted;
        try(InputStream in=Files.newInputStream(archive.toPath())){extracted=SaveArchive.extract(in,helper.toFile());}
        check(extracted.hashes.size()==6 && extracted.hashes.containsKey("game1/") && extracted.hashes.containsKey("空/"),"main writer -> helper reader includes directories and opaque files");
        check(SaveArchive.fingerprint(Map.of("空/",SaveArchive.sha256(new byte[0]))).equals("9c5696113a5ab754f9d925a091507a72e74e99bbcd985ce258b538aeb356dcd3"),"canonical UTF-8 content ID");
        denied(()->SaveArchive.fingerprint(Map.of("empty/","0".repeat(64))),"directory digest must be SHA256(empty)");
        denied(()->SaveArchive.fingerprint(Map.of("é",SaveArchive.sha256(new byte[0]),"e\u0301",SaveArchive.sha256(new byte[0]))),"canonical Unicode alias in manifest");
        denied(()->SaveArchiveCodec.readExportArchive(new ByteArrayInputStream(zip("é","e\u0301")),dir(base,"unicode-alias")),"canonical Unicode alias in ZIP");
        Path aliasesOnDisk=dir(base,"unicode-alias-input");
        Files.writeString(aliasesOnDisk.resolve("é"),"a"); Files.writeString(aliasesOnDisk.resolve("e\u0301"),"b");
        denied(()->SaveArchiveCodec.writeRestoreArchive(aliasesOnDisk,base.resolve("unicode-alias.zip").toFile()),"canonical Unicode alias on disk");
        denied(()->SaveArchive.extract(new ByteArrayInputStream(zip("é","e\u0301")),dir(base,"helper-unicode-alias").toFile()),"canonical Unicode alias in helper ZIP reader");
        ByteArrayOutputStream exported=new ByteArrayOutputStream();SaveArchive.write(helper.toFile(),extracted,exported);
        SaveArchiveCodec.Inventory back=SaveArchiveCodec.readExportArchive(new ByteArrayInputStream(exported.toByteArray()),dir(base,"back"));
        check(back.hashes.equals(extracted.hashes),"helper writer -> main reader hashes");
        check(back.bytes==extracted.bytes,"roundtrip bytes");
        check(SaveArchive.fingerprint(back.hashes).equals(extracted.fingerprint()),"cross-protocol canonical fingerprint");
        check(Arrays.equals(Files.readAllBytes(base.resolve("back/game1/game.dat")),Files.readAllBytes(game.resolve("game.dat"))),"binary save preserved");
        check(Files.getLastModifiedTime(base.resolve("back/game1/game.dat")).toMillis()/1000==Files.getLastModifiedTime(game.resolve("game.dat")).toMillis()/1000,"mtime second preserved");
        for(String name:List.of("game1/../escape","game1/NUL","game1/a.","game1/a\\b","bad?name")){
            denied(()->SaveArchiveCodec.validateName(name),"unsafe name "+name);
        }
        denied(()->SaveArchiveCodec.readExportArchive(new ByteArrayInputStream(zip("game1/game.dat","game1/A.dat","game1/a.dat")),dir(base,"aliases")),"case collision");
        denied(()->SaveArchiveCodec.readExportArchive(new ByteArrayInputStream(zip("game1/level.dat")),dir(base,"incomplete")),"missing directory entry");
        Path nonempty=dir(base,"nonempty");Files.writeString(nonempty.resolve("existing"),"keep");
        denied(()->SaveArchiveCodec.readExportArchive(new ByteArrayInputStream(zip()),nonempty),"nonempty target");
        check(Files.readString(nonempty.resolve("existing")).equals("keep"),"nonempty target retained");
        Path linked=dir(base,"linked");Files.createSymbolicLink(linked.resolve("rankings.dat"),local.resolve("rankings.dat"));
        denied(()->SaveArchiveCodec.writeRestoreArchive(linked,base.resolve("link.zip").toFile()),"linked input");
        Path future=dir(base,"future");Files.writeString(future.resolve("rankings.dat"),"future");Files.setLastModifiedTime(future.resolve("rankings.dat"),FileTime.fromMillis(2147483648000L));
        SaveArchiveCodec.writeRestoreArchive(future,base.resolve("future.zip").toFile());
        check(Files.size(base.resolve("future.zip"))>22,"out-of-range timestamp does not reject file");
        Path empty=dir(base,"empty");File emptyZip=base.resolve("empty.zip").toFile();SaveArchiveCodec.writeRestoreArchive(empty,emptyZip);
        try(InputStream input=Files.newInputStream(emptyZip.toPath())){check(SaveArchive.extract(input,dir(base,"helperempty").toFile()).hashes.isEmpty(),"empty save set roundtrip");}
        check(Arrays.equals(emptyZip(),Files.readAllBytes(emptyZip.toPath())),"main writes canonical 22-byte empty EOCD");
        try(ZipFile zip=new ZipFile(emptyZip)){check(zip.size()==0,"empty archive readable by ZipFile");}
        try(ZipInputStream zip=new ZipInputStream(Files.newInputStream(emptyZip.toPath()))){check(zip.getNextEntry()==null,"empty archive readable by ZipInputStream");}
        SaveArchive.Inventory emptyInventory=SaveArchive.extract(new ByteArrayInputStream(emptyZip()),dir(base,"inventoryempty").toFile());
        class TrackedOutput extends ByteArrayOutputStream {boolean closed;@Override public void close()throws IOException{closed=true;super.close();}}
        TrackedOutput helperEmpty=new TrackedOutput();SaveArchive.write(empty.toFile(),emptyInventory,helperEmpty);
        check(helperEmpty.closed,"empty helper writer retains close ownership");
        check(Arrays.equals(emptyZip(),helperEmpty.toByteArray()),"helper writes canonical 22-byte empty EOCD");
        check(SaveArchiveCodec.readExportArchive(new ByteArrayInputStream(helperEmpty.toByteArray()),dir(base,"mainempty")).hashes.isEmpty(),"empty helper writer -> main reader");
        denied(()->SaveArchive.write(empty.toFile(),new SaveArchive.Inventory(Map.of(),1),new ByteArrayOutputStream()),"empty helper inventory must still have zero bytes");
        Path emptyDirectories=dir(base,"emptydirs");dir(emptyDirectories,"game1");File directoryZip=base.resolve("emptydirs.zip").toFile();SaveArchiveCodec.writeRestoreArchive(emptyDirectories,directoryZip);
        try(InputStream input=Files.newInputStream(directoryZip.toPath())) {
            SaveArchive.Inventory directories=SaveArchive.extract(input,dir(base,"emptydirback").toFile());
            check(directories.hashes.equals(Map.of("game1/",SaveArchive.sha256(new byte[0]))),"empty directory preserved");
        }
        ByteArrayOutputStream corruptZip=new ByteArrayOutputStream();
        try(ZipOutputStream out=new ZipOutputStream(corruptZip)) {
            byte[] data="known payload".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            CRC32 crc=new CRC32();crc.update(data);
            ZipEntry entry=new ZipEntry("payload");entry.setMethod(ZipEntry.STORED);entry.setSize(data.length);entry.setCrc(crc.getValue());
            out.putNextEntry(entry);out.write(data);out.closeEntry();
        }
        byte[] corrupt=corruptZip.toByteArray();corrupt[30+"payload".length()]^=0x40;
        denied(()->SaveArchiveCodec.readExportArchive(new ByteArrayInputStream(corrupt),dir(base,"corrupt")),"corrupted nonempty archive rejected");
        System.out.println("PASS: "+count+" main/helper archive interoperability assertions; real production codec classes.");
    }
}
