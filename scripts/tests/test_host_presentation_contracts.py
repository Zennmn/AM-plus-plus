import importlib.util
import json
from pathlib import Path
import struct
import unittest


SPEC = importlib.util.spec_from_file_location(
    'host_profile', Path(__file__).resolve().parents[1] / 'verify-host-profile.py'
)
VERIFIER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(VERIFIER)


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
