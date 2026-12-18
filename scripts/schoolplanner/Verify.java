// Run in Java source-file mode with Morphe Desktop on the classpath.
import com.android.apksig.ApkVerifier;
import com.android.apksig.internal.apk.AndroidBinXmlParser;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.iface.instruction.*;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.zip.ZipFile;

class Verify {
    static final String APP = "Ldaldev/android/gradehelper/";
    static final String DRAWER = "Ljj/e$a;->a";
    static final String START = APP + "MainActivity;->onCreate";
    // Instruction indexes in the pinned original. Check the original branch target as well as its opcode.
    static final Map<String, Integer> PROMPTS = Map.of(
        APP + "home/a;->a", 72, "Lsk/a0;->w", 104, "Lsk/l0;->f", 100
    );
    static final String ANALYTICS = "firebase_analytics_collection_deactivated";
    static final String CRASHLYTICS = "firebase_crashlytics_collection_enabled";
    final Map<String, List<Instruction>> methods = new HashMap<>();

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    Verify(File apk) throws Exception {
        // Morphe Desktop emits v2 signatures, supported from Android 7.
        var signature = new ApkVerifier.Builder(apk).setMinCheckedPlatformVersion(24).build().verify();
        check(signature.isVerified(), apk + " signature failed " + signature.getAllErrors());
        var wanted = new HashSet<>(List.of(DRAWER, START, "Lfi/c;->o", "Lfi/c;->l", "Lxk/e;->d"));
        wanted.addAll(PROMPTS.keySet());
        var dex = DexFileFactory.loadDexContainer(apk, null);
        for (String entry : dex.getDexEntryNames()) {
            for (var cls : dex.getEntry(entry).getDexFile().getClasses()) {
                for (var method : cls.getMethods()) {
                    String key = cls.getType() + "->" + method.getName();
                    if (!wanted.contains(key)) continue;
                    var code = new ArrayList<Instruction>();
                    method.getImplementation().getInstructions().forEach(code::add);
                    check(methods.put(key, code) == null, "Duplicate " + key);
                }
            }
        }
        check(methods.keySet().equals(wanted), apk + " missing a target method");
    }

    static Map<String, Boolean> firebaseFlags(File apk) throws Exception {
        var flags = new HashMap<String, Boolean>();
        try (var zip = new ZipFile(apk)) {
            var bytes = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readAllBytes();
            var xml = new AndroidBinXmlParser(ByteBuffer.wrap(bytes));
            while (xml.next() != AndroidBinXmlParser.EVENT_END_DOCUMENT) {
                if (xml.getEventType() != AndroidBinXmlParser.EVENT_START_ELEMENT ||
                    xml.getDepth() != 3 || !xml.getName().equals("meta-data")) continue;
                String name = "";
                int value = -1;
                for (int i = 0; i < xml.getAttributeCount(); i++) {
                    if (xml.getAttributeName(i).equals("name")) name = xml.getAttributeStringValue(i);
                    if (xml.getAttributeName(i).equals("value")) value = i;
                }
                if (name.equals(ANALYTICS) || name.equals(CRASHLYTICS)) {
                    check(flags.put(name, xml.getAttributeBooleanValue(value)) == null, "Duplicate " + name);
                }
            }
        }
        return flags;
    }

    static boolean references(Instruction insn, String target) {
        return insn instanceof ReferenceInstruction ref && ref.getReference().toString().contains(target);
    }

    List<String> drawerItems() {
        var items = new ArrayList<String>();
        var code = methods.get(DRAWER);
        for (int i = 3; i < code.size(); i++) {
            if (references(code.get(i), "Ljj/f;->a(Ljj/d;)V")) {
                items.add(((ReferenceInstruction) code.get(i - 3)).getReference().toString());
            }
        }
        return items;
    }

    void verify(File file, boolean ads, boolean apple, boolean rating, boolean analytics, boolean crashes) throws Exception {
        var patched = new Verify(file);
        for (String key : List.of("Lfi/c;->o", "Lfi/c;->l", "Lxk/e;->d")) {
            boolean skipped = key.equals("Lxk/e;->d") ? rating : ads;
            check((patched.methods.get(key).get(0).getOpcode() == Opcode.RETURN_VOID) == skipped, key);
        }
        check(patched.methods.get(START).stream().anyMatch(i -> references(i, "->requestConsentInfoUpdate(")) != ads,
            "Ad consent request");
        var expected = drawerItems();
        if (ads) check(expected.remove("Ljj/c;->G:Ljj/c;"), "Missing Remove ads entry");
        if (apple) check(expected.remove("Ljj/c;->J:Ljj/c;"), "Missing iOS entry");
        check(patched.drawerItems().equals(expected), "Unexpected drawer changes");
        PROMPTS.forEach((key, index) -> {
            var before = methods.get(key);
            var after = patched.methods.get(key);
            check(before.size() == after.size() && before.get(index).getOpcode() == Opcode.IF_NEZ, key);
            for (int i = 0; i < before.size(); i++) {
                var wanted = ads && i == index ? Opcode.GOTO_16 : before.get(i).getOpcode();
                check(after.get(i).getOpcode() == wanted, key + " opcode " + i);
                if (before.get(i) instanceof OffsetInstruction branch) {
                    check(((OffsetInstruction) after.get(i)).getCodeOffset() == branch.getCodeOffset(), key + " jump " + i);
                }
            }
        });
        var flags = new HashMap<String, Boolean>();
        if (analytics) flags.put(ANALYTICS, true);
        if (crashes) flags.put(CRASHLYTICS, false);
        check(firebaseFlags(file).equals(flags), "Wrong Firebase flags in " + file);
        System.out.println("Verified signature, DEX and Firebase flags in " + file);
    }

    public static void main(String[] args) throws Exception {
        var original = new Verify(new File(args[0], "base.apk"));
        original.verify(new File(args[0], "default.apk"), true, true, true, false, false);
        original.verify(new File(args[0], "first.apk"), false, true, false, true, false);
        original.verify(new File(args[0], "second.apk"), false, false, true, false, true);
        original.verify(new File(args[0], "all.apk"), true, true, true, true, true);
    }
}
