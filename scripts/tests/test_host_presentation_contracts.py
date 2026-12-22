import importlib.util
import io
import json
from pathlib import Path
import struct
from tempfile import TemporaryDirectory
import unittest
import zipfile
from unittest.mock import patch


SPEC = importlib.util.spec_from_file_location(
    'host_profile', Path(__file__).resolve().parents[1] / 'verify-host-profile.py'
)
VERIFIER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(VERIFIER)

DATA_SPEC = importlib.util.spec_from_file_location(
    'profile_data', Path(__file__).resolve().parents[1] / 'verify-profile-data.py'
)
DATA = importlib.util.module_from_spec(DATA_SPEC)
DATA_SPEC.loader.exec_module(DATA)


class HostPackageInputsTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def make_apk(self, name, split=None):
        path = self.root / name
        identity = (f'split="{split}"' if split else
                    'android:versionName="test" android:versionCode="42"')
        with zipfile.ZipFile(path, 'w') as apk:
            apk.writestr('AndroidManifest.xml',
                         '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
                         f'package="com.apple.android.music" {identity}/>')
            apk.writestr('classes.dex', path.stem)
            apk.writestr(f'res/layout/{path.stem}.xml', '')
        return path

    def verify(self, paths, expected):
        profile = dict(version_code='42', methods={}, fields={},
                       layouts=[f'res/layout/{path.stem}.xml' for path in expected])
        with patch('sys.argv', ['verify-host-profile.py', *map(str, paths), '--glass']), \
                patch.object(VERIFIER, 'PROFILES', {('test', '42'): profile}), \
                patch.object(VERIFIER, 'dex_classes', return_value={}) as dex, \
                patch('sys.stdout', new_callable=io.StringIO) as output:
            VERIFIER.main()
        self.assertIn(f'base apk: {expected[0].name}\n', output.getvalue())
        self.assertEqual([call.args[0] for call in dex.call_args_list],
                         [path.stem.encode() for path in expected])

    def test_directory_and_explicit_paths_scan_base_first_and_all_splits(self):
        base = self.make_apk('base.apk')
        feature = self.make_apk('audio.apk', 'audio')
        config = self.make_apk('split_config.xxhdpi.apk', 'config.xxhdpi')
        metadata = self.root / 'manifest.json'
        metadata.write_text('{"version_code":42}', encoding='utf-8')
        self.verify([self.root], [base, feature, config])
        metadata.write_text('{"version_code":43}', encoding='utf-8')
        with self.assertRaisesRegex(SystemExit, 'manifest disagrees'):
            self.verify([self.root], [])
        self.verify([config, base, feature], [base, config, feature])

    def test_single_apk_and_containers(self):
        base = self.make_apk('com.apple.android.music.apk')
        config = self.make_apk('split_config.arm64_v8a.apk', 'config.arm64_v8a')
        self.verify([base], [base])
        for suffix in ('.xapk', '.apks', '.apkm'):
            with self.subTest(suffix=suffix):
                path = self.root / ('bundle' + suffix)
                with zipfile.ZipFile(path, 'w') as bundle:
                    for part in (config, base):
                        bundle.write(part, part.name)
                self.verify([path], [base, config])
        with zipfile.ZipFile(base, 'a') as apk:
            apk.write(config, config.name)
        self.verify([base], [base, config])

    def test_missing_or_ambiguous_base(self):
        with self.assertRaisesRegex(SystemExit, 'No APK'):
            self.verify([self.root], [])
        first = self.make_apk('base.apk', 'renamed')
        second = self.make_apk('split_config.xxhdpi.apk', 'config.xxhdpi')
        for paths in ([self.root], [first, second]):
            with self.assertRaisesRegex(SystemExit, 'No base APK'):
                self.verify(paths, [])
        other = self.make_apk('other.apk')
        base = self.make_apk('main.apk')
        for paths in ([self.root], [other, base]):
            with self.assertRaisesRegex(SystemExit, 'Multiple base APKs'):
                self.verify(paths, [])

    def test_missing_invalid_or_unrelated_file(self):
        base = self.make_apk('base.apk')
        extra = self.root / 'notes.txt'
        extra.touch()
        for paths in ([self.root], [base, extra], [base, self.root / 'missing.apk']):
            with self.assertRaisesRegex(SystemExit, 'existing .apk file'):
                self.verify(paths, [])
        invalid = self.root / 'invalid.apk'
        invalid.touch()
        with self.assertRaisesRegex(SystemExit, 'Invalid APK'):
            self.verify([base, invalid], [])


class HostResourceContractsTest(unittest.TestCase):
    def test_future_player_needs_neither_retired_pane_nor_native_progress(self):
        profile = json.loads((DATA.DIRECTORY / '7.1.0-1635.json').read_text(encoding='utf-8'))
        profile.update(versionName='7.2.0', versionCode=1700)
        profile['verification']['version_code'] = '1700'
        del profile['retiredFragmentPane']
        profile['layoutVariants'] = dict(gradientEdges=[], lyricsFields=[])
        mix = json.loads((DATA.DIRECTORY / 'auto-mix-v1.json').read_text(encoding='utf-8'))
        del mix['progressUi']
        fetch = mix['analysisFetch']
        fetch['builds'] = {'1700': fetch['builds']['1635']}
        self.assertFalse(VERIFIER.uses_legacy_lyrics(profile))
        with TemporaryDirectory() as directory, patch.object(DATA, 'DIRECTORY', Path(directory)), \
                patch.object(VERIFIER, 'PROFILE_DIRECTORY', Path(directory)):
            for name, data in [('index.json', dict(schemaVersion=1, profiles=['7.2.0-1700.json'])),
                               ('7.2.0-1700.json', profile), ('auto-mix-v1.json', mix)]:
                (Path(directory) / name).write_text(json.dumps(data), encoding='utf-8')
            with patch('sys.stdout', io.StringIO()):
                DATA.main()
            classes = self.dex_members(profile, mix, fetch[fetch['builds']['1700']])
            failures = []
            self.assertGreater(VERIFIER.verify_fragment_contracts(profile, classes, failures), 0)
            self.assertEqual(7, VERIFIER.verify_lyric_result_submission(profile, classes, failures))
            self.assertEqual([], failures)
            # --profile can check an unpublished candidate before its production gate is enabled.
            profile.update(productionEnabled=False, capabilities={})
            VERIFIER.verify_fragment_contracts(profile, classes, failures)
            VERIFIER.verify_lyric_result_submission(profile, classes, failures)
            self.assertEqual([], failures)
            profile['standalonePlayer']['methods']['getCurrentItem']['name'] = 'wrong'
            VERIFIER.verify_fragment_contracts(profile, classes, failures)
            self.assertIn('standalonePlayer.methods.getCurrentItem', failures[0])

    @staticmethod
    def dex_members(*documents):
        # Synthesize the exact member tables consumed by the offline DEX checks.
        classes = {}

        def descriptor(name):
            primitives = dict(int='I', boolean='Z', void='V', float='F', long='J',
                              double='D', byte='B', short='S', char='C')
            return primitives.get(name, name.replace('.', '/') if name.startswith('[') else VERIFIER.class_descriptor(name))

        def visit(data):
            if not isinstance(data, dict):
                return
            if 'owner' in data and ('parameters' in data or 'type' in data):
                native = classes.setdefault(descriptor(data['owner']), dict(method_access={}, fields={}, field_access={}))
                access = 8 if data.get('static') else 0
                if 'parameters' in data:
                    signature = data.get('name', '<init>') + '(' + ''.join(map(descriptor, data['parameters'])) + ')'
                    native['method_access'][signature + descriptor(data.get('returns', 'void'))] = access
                else:
                    native['fields'][data['name']] = descriptor(data['type'])
                    native['field_access'][data['name']] = access
            for child in data.values():
                visit(child)
        for document in documents:
            visit(document)
        return classes

    def test_modern_contract_rejects_missing_live_roles_and_incomplete_upgrade_inventory(self):
        profile = json.loads((DATA.DIRECTORY / '7.1.0-1635.json').read_text(encoding='utf-8'))
        for path in ('capabilities.standalonePlayer', 'standalonePlayer.lyrics.fields.reflectionFactory',
                     'standalonePlayer.actionSheet.methods.commitNow', 'standalonePlayer.methods.onCreate',
                     'lyricsComponentPresentation.methods.setTranslationPreference', 'lyricsMenu.resources.endIcon',
                     'lyricResultSubmission.methods.resultPost', 'lyricsComponentLocalClock.methods.positionUs',
                     'lyricPronunciation.methods.requestLyrics', 'retiredFragmentPane.constructors.transaction',
                     'indexed.methodContracts.tablet-playback-get-repeat', 'fragmentChrome.members.methods.slide',
                     'startupPagePrewarm.members.methods.viewCreated', 'hookTargets.EXO_MEDIA_PLAYER'):
            with self.subTest(path=path):
                section = profile
                *parents, key = path.split('.')
                for name in parents:
                    section = section[name]
                value = section.pop(key)
                with self.assertRaises(AssertionError):
                    DATA.verify_player(profile)
                section[key] = value

    def test_future_production_fragment_requires_auto_mix_before_fetch_lookup(self):
        with TemporaryDirectory() as directory, patch.object(DATA, 'DIRECTORY', Path(directory)):
            (DATA.DIRECTORY / 'index.json').write_text('{"profiles":["future.json"]}', encoding='utf-8')
            contract = json.loads((VERIFIER.PROFILE_DIRECTORY / 'auto-mix-v1.json').read_text(encoding='utf-8'))
            contract['analysisFetch']['builds'] = {}
            (DATA.DIRECTORY / 'auto-mix-v1.json').write_text(json.dumps(contract), encoding='utf-8')
            profile = dict(family='fragment-content', productionEnabled=False, versionCode=9999)
            path = DATA.DIRECTORY / 'future.json'
            path.write_text(json.dumps(profile), encoding='utf-8')
            DATA.verify_auto_mix_contract()
            profile['productionEnabled'] = True
            path.write_text(json.dumps(profile), encoding='utf-8')
            with self.assertRaisesRegex(AssertionError, 'missing AutoMix contract: future.json'):
                DATA.verify_auto_mix_contract()

    def test_resource_roles_follow_host_lookups_and_ignore_non_resource_fields(self):
        profile = json.loads((VERIFIER.PROFILE_DIRECTORY / '7.0.0-1614.json').read_text(encoding='utf-8'))
        profile['fragmentChrome']['phone']['presentation']['hideCollapsedPlayerBackground'] = True
        resources = {path: f'{kind}/{name}' for path, kind, name in VERIFIER.host_resources(profile)}
        for path, expected in {
            'fragmentChrome.resources.topNavigation': 'id/top_nav_tabs',
            'fragmentChrome.phone.presentation.buttons': 'id/buttons_container',
            'fragmentChrome.tablet.miniBottomGapDimension': 'dimen/miniplayer_to_navtabs_spacing',
            'standalonePlayer.resources.mini': 'id/mini_player',
            'standalonePlayer.resources.artworkRadius': 'dimen/mini_player_thumbnail_radius',
            'standalonePlayer.actionSheet.resources.albumLabel': 'string/player_go_to_album',
            'standalonePlayer.audioQualitySettings.resources.destination': 'id/settings_audio_quality',
            'startupPagePrewarm.tabletNavigationResource': 'id/drawer_nav_view',
            'lyricsMenu.resources.endIcon': 'drawable/ic_actionsheet_more',
        }.items():
            self.assertEqual(expected, resources[path], path)
        retired = ('lyricsDirectEntry.', 'lyricsComponentPresentation.', 'fragmentDualPane.', 'playerRecovery.',
                   'fragmentTabletVideoHandoff.', 'autoMix.progressUi.', 'lyricsMenu.resources.rowLayout',
                   'lyricsMenu.resources.separator')
        self.assertFalse(any(key.startswith(retired)
                             or key.endswith('.hideCollapsedPlayerBackground') for key in resources))

    def test_dump_reports_each_missing_or_wrong_type_with_its_profile_path(self):
        profile = json.loads((VERIFIER.PROFILE_DIRECTORY / '7.0.0-1614.json').read_text(encoding='utf-8'))
        resources = list(VERIFIER.host_resources(profile))
        names = sorted({f'{kind}/{name}' for _, kind, name in resources})
        dump = '\n'.join(f'  resource 0x{index:08x} {name} PUBLIC' for index, name in enumerate(names))
        failures = []
        self.assertEqual(len(resources), VERIFIER.verify_resource_dump(profile, dump, failures))
        self.assertEqual([], failures)
        dump = dump.replace('bool/', 'id/').replace('color/', 'id/')
        dump = dump.replace('dimen/mini_player_thumbnail_radius', 'id/mini_player_thumbnail_radius')
        dump = dump.replace('ic_actionsheet_more', 'other')
        VERIFIER.verify_resource_dump(profile, dump, failures)
        self.assertCountEqual([
            'missing resource fragmentChrome.phone.resources.COLOR_PRIMARY: color/color_primary',
            'missing resource fragmentChrome.accentColor: color/color_primary',
            'missing resource fragmentChrome.phone.drawerQualifier: bool/useNavigationDrawer',
            'missing resource lyricsMenu.resources.endIcon: drawable/ic_actionsheet_more',
            'missing resource standalonePlayer.resources.artworkRadius: dimen/mini_player_thumbnail_radius',
        ], failures)


def instructions(*words):
    code_item = bytes(12) + struct.pack('<I', len(words)) + struct.pack(f'<{len(words)}H', *words)
    return list(VERIFIER.dex_instructions(code_item, 0))


class HostPresentationContractsTest(unittest.TestCase):
    def setUp(self):
        self.profile = json.loads((VERIFIER.PROFILE_DIRECTORY / '7.1.0-beta-1629.json').read_text(encoding='utf-8'))
        controller = 'Lcom/apple/android/music/collection/mediaapi/controller/PlaylistPageController;'
        attributes = 'Lcom/apple/android/music/mediaapi/models/internals/Attributes;'
        drawer = 'Landroidx/drawerlayout/widget/DrawerLayout;'
        self.classes = {
            'Lfn3;': {'super': 'Len3;'},
            'Len3;': {'super': None},
            controller: {
                'method_refs': [(attributes, 'getArtistName()Ljava/lang/String;'), ('Lje7;', 't()V')],
                'field_refs': [('Len3;', 'P', 'Ljava/lang/String;'), ('Len3;', 'Q', 'Ljava/lang/String;')],
                'code': {'addTrackModel()V': instructions(
                    0x106e, 0, 0, 0x000c,  # invoke getArtistName and move-result-object v0
                    0x0038, 7, 0x106e, 1, 1,  # if-eqz v0 and invoke Epoxy's mutation check
                    0x105b, 0,  # iput-object v0, v1, Len3.P
                    0x105b, 1, 0x000e,  # later write to the duration field Q
                )},
            },
            drawer: {
                'method_refs': [(drawer, 'e(I)Landroid/view/View;'), (drawer, 'n(Landroid/view/View;)V'),
                                (drawer, 'c(Landroid/view/View;Z)V')],
                'field_refs': [(drawer[:-1] + '$f;', 'd', 'I')],
                'code': {
                    # Load START and find its View, then dispatch to the open or close delegate.
                    'm()V': instructions(0x0014, 3, 0x80, 0x206e, 0, 2, 0x010c, 0x206e, 1, 0x12, 0x000e),
                    'close()V': instructions(0x0014, 3, 0x80, 0x206e, 0, 2, 0x010c, 0x306e, 2, 0x12, 0x000e),
                    'n(Landroid/view/View;)V': instructions(0x01de, 0x0201, 0x0159, 0, 0x000e),  # OPENING
                },
            },
        }

    def failures(self):
        failures = []
        self.assertEqual(2, VERIFIER.verify_playlist_and_drawer_contracts(self.profile, self.classes, failures))
        return failures

    def test_profile_matches_native_artist_store_and_start_drawer_opening(self):
        self.assertEqual([], self.failures())

    def test_string_field_used_for_duration_fails_artist_contract(self):
        roles = VERIFIER.collection_roles(self.profile)
        roles['playlist_row_model']['runtimeMemberNames']['COLLECTION_PLAYLIST_SUBTITLE_FIELD'] = 'Q'
        self.assertEqual(["COLLECTION_PLAYLIST_SUBTITLE_FIELD: 'Q' does not match getArtistName stores ['P']"], self.failures())

    def test_close_with_same_descriptor_and_start_lookup_fails_drawer_contract(self):
        chrome = self.profile['fragmentChrome']
        chrome['drawerOpen'] = chrome['members']['methods']['drawerOpen']['name'] = 'close'
        self.assertEqual(['fragmentChrome.drawerOpen: close() does not open the START drawer'], self.failures())
