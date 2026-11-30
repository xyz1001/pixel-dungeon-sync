"""Selection must reject legacy embedded runtimes without probing saves."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from test_embedded_install_contract import body

APP = Path(__file__).resolve().parents[2] / 'main/java/io/github/xyz1001/pdsync/android'


class SelectionBridgeCompatibilityTest(unittest.TestCase):
    def test_real_reply_predicate_on_host(self):
        source = (APP / 'BridgeClient.java').read_text()
        predicate = body(source, 'private static boolean wholeSaveTreeCompatible(')
        harness = r'''
import java.util.*;
public class SelectionCompatibility {
 static class Bundle extends HashMap<String,Object> {}
 // PREDICATE
 static void check(boolean value) { if (!value) throw new AssertionError(); }
 static Bundle current() {
  Bundle b=new Bundle(); b.put("accessProtocolVersion",1); b.put("metadataOnly",true);
  b.put("accessAuthenticated",true); b.put("wholeSaveTree",true);
  b.put("restoreResultVersion",1); b.put("restoreWithoutBackupVersion",1); return b;
 }
 public static void main(String[] args) {
  Bundle b=current(); check(wholeSaveTreeCompatible(b));
  b=current(); b.remove("wholeSaveTree"); check(!wholeSaveTreeCompatible(b));
  for(String key:new String[]{"accessProtocolVersion","restoreResultVersion","restoreWithoutBackupVersion"}) {
   for(Object value:new Object[]{"1",1L,-1,0,2}) {
    b=current(); b.put(key,value);
    check(wholeSaveTreeCompatible(b)==(key.equals("restoreWithoutBackupVersion") && value.equals(2)));
   }
  }
  for(String key:new String[]{"archive","snapshot"}) {b=current();b.put(key,new Object());check(!wholeSaveTreeCompatible(b));}
  b=current();b.put("wholeSaveTree","true");check(!wholeSaveTreeCompatible(b));
  b=current();b.put("accessAuthenticated",false);check(!wholeSaveTreeCompatible(b));
  b.put("authenticated",true);check(wholeSaveTreeCompatible(b));
  System.out.println("selection compatibility host assertions passed");
 }
}
'''.replace('// PREDICATE', 'private static boolean wholeSaveTreeCompatible(Bundle reply) ' + predicate)
        with tempfile.TemporaryDirectory(prefix='pdsync-selection-compat-') as temp:
            target = Path(temp) / 'SelectionCompatibility.java'
            target.write_text(harness)
            java = os.environ.get('JAVA_BIN', 'java')
            subprocess.run([java, '-m', 'jdk.compiler/com.sun.tools.javac.Main', '-d', temp, str(target)], check=True)
            subprocess.run([java, '-cp', temp, 'SelectionCompatibility'], check=True)

    def test_selection_and_discovery_gates(self):
        client = (APP / 'BridgeClient.java').read_text()
        main = (APP / 'MainActivity.java').read_text()
        for signature in ('public String authenticateAccess()', 'public boolean supportsWholeSaveTree()'):
            section = body(client, signature)
            self.assertIn('wholeSaveTreeCompatible(reply)', section)
            self.assertEqual(1, section.count('call("authenticate", null)'))
            for forbidden in ('inspectReady(', 'exportTo(', 'readSnapshot('):
                self.assertNotIn(forbidden, section)
        handshake = body(client, 'public String authenticateAccess()')
        self.assertIn('if (!wholeSaveTreeCompatible(reply)) throw upgradeRequired(null)', handshake)
        gate = body(main, 'private boolean canAdvanceGameSelection()')
        self.assertLess(gate.index('rootAuthorized()'), gate.index('COMPATIBLE_NOT_CHECKED'))
        self.assertIn('"READY".equals(this.bridgeAccessCode)', gate)
        discovery = body(main, 'private void readInstallationReadiness()')
        self.assertLess(discovery.index('if (this.rootGame != null)'), discovery.index('requireInstalledCurrentRuntime'))
        self.assertIn('this.bridgeAccessCode = "COMPATIBLE_NOT_CHECKED"', discovery)
        self.assertIn('this.readinessState.withAccessCode(this.bridgeAccessCode)', discovery)
        proof = body(client, 'static void requireInstalledCurrentRuntime(')
        self.assertIn('current.equals(InstalledBridgeProtocol.requireKnownRuntime', proof)
        self.assertIn('InstalledBridgeResolver.requireUnchanged', proof)
        self.assertNotIn('call(', proof)
        selection = body(main, 'private SharedGameSelectionState gameSelectionState()')
        self.assertNotIn('BRIDGE_CLIENT_04', selection)
        self.assertNotIn('upgradeRequired', selection)
        modification = body(main, 'private void beginModification()')
        self.assertLess(modification.index('requireInstalledCurrentRuntime'), modification.index('authenticateInstalledBridge'))
        self.assertIn('if (!"PURE_HANDSHAKE_REQUIRED".equals(failure.code)) throw failure', modification)
        self.assertIn('owner.requestPrepare(packageName, null)', modification)
        preparation = (APP / 'prepare/GamePreparationService.java').read_text()
        prepare = body(preparation, 'public synchronized PreparedPair prepareInstalledGame(')
        self.assertIn('reuseInstalledPreparation(game, ApkArchive.sha256(runtimeBytes))', prepare)
        self.assertIn('return prepare(sources, new ByteArrayInputStream(runtimeBytes), consent, game)', prepare)
        reuse = body(preparation, 'private PreparedPair reuseInstalledPreparation(')
        self.assertIn('!requestedRuntimeSha256.equals(preparedPairLoadReceipt.runtimeDexSha256)) return null', reuse)


if __name__ == '__main__':
    unittest.main()
