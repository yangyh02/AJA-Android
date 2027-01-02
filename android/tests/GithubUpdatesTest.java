package io.github.yangyh02.aja;
import org.json.*;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class GithubUpdatesTest {
    static JSONObject asset(String name) throws Exception {
        return new JSONObject().put("name",name).put("size",12345).put("state","uploaded")
                .put("digest","sha256:" + String.join("", Collections.nCopies(64,"1")))
                .put("browser_download_url","https://invalid.example/fake");
    }
    static JSONObject release(String tag, String... names) throws Exception {
        JSONArray a = new JSONArray();
        for (String name:names) a.put(asset(name));
        return new JSONObject().put("draft",false).put("prerelease",false).put("tag_name",tag).put("assets",a);
    }
    static GithubUpdates plan(JSONArray input) throws Exception {
        return GithubUpdates.parse(input.toString(),"0.2.19","20261231.3","20261230.2","20261230.2");
    }
    static void check(boolean condition) { if (!condition) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        JSONArray upgrade = new JSONArray().put(release("v1.0.2","AJA-1.0.2.apk","AJA-1.0.2.apk.sha256"));
        for (String current : Arrays.asList("1.0.0", "1.0.1")) {
            GithubUpdates update = GithubUpdates.parse(upgrade.toString(),current,"20270101.6","20270101.6","0");
            check(update.apk.version.equals("1.0.2") && update.packs.isEmpty());
            check(update.apk.installer.url.equals(GithubUpdates.RELEASES + "/download/v1.0.2/AJA-1.0.2.apk"));
            check(update.apk.installer.size == 12345);
        }
        check(GithubUpdates.parse(upgrade.toString(),"1.0.2","0","0","0").apk==null);
        JSONObject next = release("v1.0.4","AJA-1.0.4.apk");
        JSONArray updateList = new JSONArray().put(next);
        JSONObject apk = next.getJSONArray("assets").getJSONObject(0);
        apk.remove("digest");
        check(plan(updateList).apk.installer == null);
        check(plan(updateList).apk.githubPage.equals(GithubUpdates.RELEASES + "/tag/v1.0.4"));
        apk.put("digest","sha256:invalid");
        check(plan(updateList).apk.installer == null);
        apk.put("size", 1L << 30).put("digest","sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        check(plan(updateList).apk.installer == null);
        apk.put("size",3);
        GithubUpdates.Pack installer = plan(updateList).apk.installer;
        Path file = Files.createTempFile("aja-test", ".tmp");
        try {
            Files.write(file, new byte[]{97,98,99});
            check(GithubUpdates.matches(installer,file.toFile()));
            Files.write(file, new byte[]{97,98,90});
            check(!GithubUpdates.matches(installer,file.toFile()));
            Files.write(file, new byte[]{97,98});
            check(!GithubUpdates.matches(installer,file.toFile()));
        } finally { Files.deleteIfExists(file); }
        JSONArray index = new JSONArray().put(release("v0.2.19-test","AJA-0.2.19-test.apk"))
                .put(release("packs-v2","AJA-tasks-20270101.1.ajatask"))
                .put(release("packs-v1","AJA-tasks-20270101.1.ajatask").put("draft",true));
        check(plan(index).packs.isEmpty() && plan(index).apk == null);
        index.put(release("v2.0.1-test","AJA-2.0.1-test.apk"))
             .put(release("v3.0.0","AJA-3.0.0.apk").put("prerelease",true))
             .put(release("v3.0.1","AJA-3.0.1.apk").put("draft",true))
             .put(release("v4.0.0","AJA-4.0.1.apk"));
        check(plan(index).apk == null);
        String mirror = "[Mirror 酱高速下载](https://mirrorchyan.com/zh/projects?rid=Sample-1&source=aja_android_release)";
        JSONObject stable = release("v1.0.0","AJA-1.0.0.apk","AJA-1.0.0.apk.sha256");
        index.put(stable);
        check(plan(index).apk.mirrorPage == null);
        check(plan(index).apk.githubPage.equals(GithubUpdates.RELEASES+"/tag/v1.0.0"));
        for (String invalid : Arrays.asList(mirror.replace(".com/",".com.example.org/"),
                mirror.replace("https:","http:"), mirror.replace("&source=", "&cdk="),
                mirror.replace("Sample-1","Sample-1%2fexample"), mirror.replace("Sample-1","../abc"))) {
            stable.put("body",invalid);
            check(plan(index).apk.mirrorPage == null);
        }
        stable.put("body","说明\r\n"+mirror+"\r\n");
        check(plan(index).apk.mirrorPage.equals("https://mirrorchyan.com/zh/projects?rid=Sample-1&source=aja_android_update"));
        check(GithubUpdates.parse(index.toString(),"1.0.0","0","0","0").apk==null);
        index.put(release("v1.10.0","AJA-1.10.0.apk"));
        index.put(release("v1.9.0","AJA-1.9.0.apk").put("body",mirror));
        check(plan(index).apk.version.equals("1.10.0") && plan(index).apk.mirrorPage==null);
        JSONObject assets = release("packs-v1","AJA-tasks-20261231.3.ajatask","AJA-tasks-20261231.9.ajatask",
                "AJA-tasks-20261231.10.ajatask","AJA-tasks-20270101.1.ajares","../AJA-scenes-20270101.1.ajares",
                "AJA-full-20261230.3.ajares","AJA-scenes-20261230.3.ajares").put("prerelease",true);
        index.put(assets).put(release("v0.2.20-test","AJA-0.2.20-test.apk"));
        GithubUpdates u = plan(index);
        check(u.apk.version.equals("1.10.0") && u.packs.size()==2 && u.packs.get(0).kind.equals("full"));
        check(u.packs.get(1).version.equals("20261231.10") && u.packs.get(1).url.startsWith(GithubUpdates.RELEASES+"/download/packs-v1/"));
        JSONArray list = assets.getJSONArray("assets");
        list.put(asset("AJA-scenes-20261231.1.ajares"));
        check(plan(index).packs.size()==3);
        check(GithubUpdates.parse(index.toString(),"0.2.21","20261231.10","20261231.1","20261230.3").packs.isEmpty());
        check(!GithubUpdates.trusted(new URL("http://github.com")) && !GithubUpdates.trusted(new URL("https://github.com.example.org")));
        check(GithubUpdates.trusted(new URL("https://release-assets.githubusercontent.com/download")));
        for (JSONObject bad : Arrays.asList(asset("AJA-tasks-20270101.3.ajatask").put("digest","sha256:wrong"),
                asset("AJA-full-20270101.1.ajares").put("size",1L<<31))) {
            list.put(bad);
            try { plan(index); throw new AssertionError(); } catch (java.io.IOException expected) {}
            list.remove(list.length()-1);
        }
        System.out.println("Offline update checks passed");
        if (args.length == 1) {
            String live = GithubUpdates.index();
            check(args[0].equals(GithubUpdates.parse(live,"0.0.0","0","0","0").apk.version));
            check(GithubUpdates.parse(live,args[0],"0","0","0").apk==null);
            System.out.println("GitHub live check passed for " + args[0]);
        }
    }
}
