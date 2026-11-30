import os
from pathlib import Path
import tempfile
from unittest import TestCase, main
from unittest.mock import patch
import release
import release_android_source

class ReleaseGateTests(TestCase):
    def test_android_only_never_checks_desktop_or_publishes(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory)
            out=root/'dist'; out.mkdir()
            apk=out/'PDSync-1.0.0-android.apk'; apk.write_bytes(b'signed')
            with patch.dict(os.environ,{'RELEASE_TAG':'v1.0.0'},clear=True), \
                 patch.object(release,'ROOT',root), \
                 patch.object(release,'version',return_value=dict(name='1.0.0',code=1)), \
                 patch.object(release,'sign_android',return_value=(apk,'a'*64)), \
                 patch.object(release,'release_exists') as lookup:
                release.main(android_only=True)
            lookup.assert_not_called()
            self.assertEqual('4a3cdfae6f291c8f544daea5b72905cf9e74c1ed427d831ad0d7ca00c73c794d  '+apk.name+'\n',
                             (out/'SHA256SUMS.txt').read_text())

    def test_verify_only_signs_checks_all_packages_without_github_access(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory)
            out=root/'dist';out.mkdir()
            pin='a'*64
            (root/'tools/ci').mkdir(parents=True)
            (root/'tools/ci/android-signer.sha256').write_text(pin)
            for suffix in ('android.apk','windows-x64.exe','windows-x64-portable.zip','linux-x64.deb','linux-x64.pkg.tar.zst','darwin-arm64.dmg'):
                (out/('PDSync-1.0.0-'+suffix)).write_bytes(b'fixture')
            def external(*args,**kwargs):
                if 'badging' in args: return "versionCode='1' versionName='1.0.0'"
                if 'verify' in args: return 'Signer #1 certificate SHA-256 digest: '+pin
                self.assertNotEqual('gh',str(args[0]))
            env=dict(ANDROID_HOME=directory,PDSYNC_KEYSTORE_BASE64='Zml4dHVyZQ==',PDSYNC_KEY_ALIAS='fixture',PDSYNC_STORE_PASSWORD='fixture',PDSYNC_KEY_PASSWORD='fixture')
            with patch.dict(os.environ,env,clear=True),patch.object(release,'ROOT',root),patch.object(release,'version',return_value=dict(name='1.0.0',code=1,prerelease=False)),patch.object(release,'run',side_effect=external) as calls,patch.object(release,'release_exists') as lookup:
                release.main(verify_only=True)
            lookup.assert_not_called()
            self.assertEqual(6,len((out/'SHA256SUMS.txt').read_text().splitlines()))
            self.assertTrue(any(root/'tools/ci/SignApk.java' in c.args for c in calls.call_args_list))
            self.assertFalse(any('fixture' in c.args for c in calls.call_args_list))
            self.assertEqual(2,sum('verify' in c.args for c in calls.call_args_list))

    def test_missing_signer_stops_before_external_commands(self):
        with patch.dict(os.environ,{'RELEASE_TAG':'v'+release.version()['name']},clear=True), patch.object(release,'run') as run:
            with self.assertRaisesRegex(SystemExit,'Missing required signing secret'):
                release.main()
            run.assert_not_called()
    def test_wrong_tag_stops_before_external_commands(self):
        with patch.dict(os.environ,{'RELEASE_TAG':'v99.99.99'},clear=True), patch.object(release,'run') as run:
            with self.assertRaises(ValueError): release.main()
            run.assert_not_called()
    def test_ambiguous_release_lookup_does_not_create(self):
        with patch.dict(os.environ,{'GH_REPO':'example/project'}), patch.object(release.subprocess,'run') as run:
            run.return_value.returncode=1
            run.return_value.stderr='network timeout'
            with self.assertRaisesRegex(RuntimeError,'no publication attempted'):
                release.release_exists('v1.0.0')
    def test_missing_release_is_explicit_404(self):
        with patch.dict(os.environ,{'GH_REPO':'example/project'}), patch.object(release.subprocess,'run') as run:
            run.return_value.returncode=1
            run.return_value.stderr='HTTP 404'
            self.assertFalse(release.release_exists('v1.0.0'))

class AndroidSourceTests(TestCase):
    def test_source_gates(self):
        source=dict(event='push',status='completed',path='.github/workflows/packages.yml',
                    head_branch='v1.0.0',head_sha='abc',
                    repository={'full_name':'a/b'},head_repository={'full_name':'a/b'})
        job=dict(name='android',status='completed',conclusion='success')
        release_android_source.validate(source,[job],'a/b','v1.0.0','abc')
        for key, value in [('event','pull_request'),('status','in_progress'),('path','other'),
                           ('head_branch','main'),('head_sha','bad'),
                           ('repository',{'full_name':'evil/b'}),('head_repository',{'full_name':'evil/b'})]:
            with self.subTest(key=key), self.assertRaises(ValueError):
                release_android_source.validate({**source,key:value},[job],'a/b','v1.0.0','abc')
        for jobs in ([], [{**job,'conclusion':'failure'}], [job,job]):
            with self.assertRaises(ValueError):
                release_android_source.validate(source,jobs,'a/b','v1.0.0','abc')
        with self.assertRaises(ValueError):
            release_android_source.validate(source,[job],'a/b','v1.0.0-rc1','abc')

if __name__=='__main__': main()
