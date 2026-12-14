#!/usr/bin/env python3
"""Validate packaged profile data and frozen compatibility snapshots without a device."""
from pathlib import Path
import json
import re

ROOT = Path(__file__).resolve().parents[1]
DIRECTORY = ROOT / 'host-applemusic/src/main/resources/host-profiles'

RETIRED_NATIVE_LYRIC_INDEXED_ROLES = {
    'classes': {'CJK_KARAOKE_ANIMATION_OWNER', 'CJK_UNICODE_BLOCK_HELPER_OWNER'},
    'methods': {'CJK_KARAOKE_ANIMATION_METHOD', 'CJK_UNICODE_BLOCK_HELPER_METHOD'},
    'methodContracts': {'cjk-karaoke-animation-method', 'cjk-unicode-block-predicate-method'},
}

def main():
    index = json.loads((DIRECTORY/'index.json').read_text(encoding='utf-8'))
    assert index['schemaVersion'] == 1
    verify_auto_mix_contract()
    tuples = set()
    target_count = 0
    for filename in index['profiles']:
        path = (DIRECTORY/filename).resolve()
        assert path.parent == DIRECTORY.resolve()
        profile = json.loads(path.read_text(encoding='utf-8'))
        key = (profile['packageName'],profile['versionName'],profile['versionCode'])
        assert key not in tuples, f'duplicate tuple: {key}'
        tuples.add(key)
        assert filename == f"{key[1]}-{key[2]}.json"
        assert profile['schemaVersion'] == 1
        assert profile['family'] in ('legacy-activity', 'fragment-content')
        assert profile['verification']['version_code'] == str(key[2])
        assert 'autoMixProbeContract' not in profile
        if 'autoMix' in profile:
            assert profile['autoMix'] == 1 and key[2] >= 1614 and profile['productionEnabled'], filename
        if 'fragmentChrome' in profile:
            chrome = profile['fragmentChrome']
            for group in (profile['chrome']['resources'], chrome['phone']['resources']):
                for role, resource in group.items():
                    expected = 'id'
                    if role == 'COLOR_PRIMARY':
                        expected = 'color'
                    elif role in ('MINIPLAYER_HEIGHT', 'NAVIGATION_TABS_HEIGHT', 'SHADOW_HEIGHT'):
                        expected = 'dimen'
                    assert resource['type'] == expected, (
                        f"{filename}: {role} expects {expected}, got {resource['type']}"
                    )
            for role in ('drawerOf', 'drawerOpen'):
                assert chrome[role] == chrome['members']['methods'][role]['name'], (
                    f'inconsistent fragmentChrome.{role}: {filename}'
                )
            assert chrome['drawerOpen'] not in ('close', 'closeDrawer', 'closeDrawers'), (
                f'drawerOpen maps to a closing method: {filename}'
            )
        legacy_lyrics = profile['family'] == 'legacy-activity' or 'lyricsComponent' not in profile
        component_sections = {'lyricsComponent', 'lyricsComponentLocalClock',
                              'lyricsDirectEntry', 'lyricsComponentPresentation'}
        if legacy_lyrics:
            assert component_sections.isdisjoint(profile), f'legacy lyrics cannot enable the component: {filename}'
        elif profile['productionEnabled']:
            assert {'lyricBlur', 'lyricWrapSweep', 'lyricBackgroundHighlight',
                    'cjk'}.isdisjoint(profile), f'native lyric effects in a component profile: {filename}'
            pronunciation = profile.get('lyricPronunciation', {})
            assert set(pronunciation.get('methods', {})) == {'requestLyrics'}, (
                f'component profile must declare only the official pronunciation request: {filename}'
            )
            if profile['versionCode'] >= 1614:
                presentation = profile.get('lyricsComponentPresentation', {})
                assert presentation.get('contractVersion') == 2, f'missing lyrics presentation v2: {filename}'
                layout = presentation.get('pronunciationLayout', {})
                getter = layout.get('methods', {}).get('getOption', {})
                observer = layout.get('methods', {}).get('optionChanged', {})
                fragment = layout.get('fields', {}).get('observerFragment', {})
                assert getter.get('owner') and getter.get('name') and getter.get('returns'), filename
                assert getter.get('static') is True and getter.get('parameters') == [], filename
                assert observer.get('owner') and observer.get('name') == 'onChanged', filename
                assert observer.get('static') is False and observer.get('returns') == 'void', filename
                assert observer.get('parameters') == [getter['returns']], filename
                assert fragment.get('owner') == observer['owner'] and fragment.get('static', False) is False, filename
                assert fragment.get('name') and fragment.get('type') == presentation['fields']['viewModel']['owner'], filename
        if 'lyricWrapSweep' in profile:
            wrap = profile['lyricWrapSweep']
            assert wrap.get('contractVersion') == 1, f'missing wrap sweep contract: {filename}'
            required_wrap = {
                'methods': {'build', 'update', 'rushUpdate', 'fadeUpdate', 'staticMask', 'rebind', 'bind', 'recycle', 'document',
                            'clearMasks', 'textView', 'maskUpdate', 'animationTag', 'mediaBrowser',
                            'mediaPosition', 'seek', 'pause', 'pauseRequested', 'resume'},
                'fields': {'topMasks', 'bottomMasks', 'maskFirst', 'maskLast', 'wordBegin', 'wordDuration',
                           'bindingRoot', 'holderBinding', 'adapterCallback', 'callbackFragment', 'featherPixels',
                           'listenerMask', 'listenerColors', 'listenerFeather', 'listenerRtl', 'wordText', 'wordAnimator',
                           'words', 'backgroundWords', 'pronunciationWords', 'pronunciationBackgroundWords',
                           'foregroundInactiveColors', 'backgroundInactiveColors', 'fadeMask'},
            }
            for group, roles in required_wrap.items():
                assert roles <= wrap.get(group, {}).keys(), f'missing wrap sweep {group}: {filename}'
            assert profile['productionEnabled'], f'wrap sweep must use an enabled exact profile: {filename}'
        artist_targets = profile['hookTargets'].get('ARTIST_SURFACE_CLASSES', [])
        artist_roles = [target['runtimeMemberNames'].get('ARTIST_RUNTIME_ROLE') for target in artist_targets]
        compose_roles = {'compose_profile_view_model', 'compose_profile_success_state'}
        if 'artistComposeProfile' in profile or compose_roles.intersection(artist_roles):
            assert all(artist_roles.count(role) == 1 for role in compose_roles), f'incomplete Compose artist roles: {filename}'
            contract = profile.get('artistComposeProfile', {})
            assert contract.get('contractVersion') == 1, f'missing Compose artist contract: {filename}'
            required = {
                'methods': {'setUiState', 'headerData', 'shelves', 'entityType', 'entityTitle', 'entityViews', 'viewEntities'},
                'fields': {'id', 'title', 'header', 'shelves', 'entity', 'revision'},
                'constructors': {'success'},
            }
            for group, roles in required.items():
                assert roles <= contract.get(group, {}).keys(), f'missing Compose artist {group}: {filename}'
            assert contract.get('artistType') and contract.get('topSongsView'), f'missing Compose artist semantic keys: {filename}'
        if not profile['productionEnabled']:
            assert not any(profile['capabilities'].values())
        if profile['productionEnabled'] and profile['family'] == 'fragment-content':
            for point in ('LOCAL_MEDIA_PLAYER_METADATA_UPDATED', 'LOCAL_MEDIA_PLAYER_INDEX_CHANGED',
                          'LOCAL_MEDIA_PLAYER_CONTROLLER_STATE'):
                targets = profile['hookTargets'].get(point, [])
                assert targets, f'missing required metadata bootstrap: {filename}/{point}'
                for target in targets:
                    assert target['methodName'] and target['parameterTypeNames'] is not None
                    assert target['returnTypeName'] == 'void' and target['isStatic'] is False
                    assert not target['allowFirstMatch']
            state = profile['hookTargets']['LOCAL_MEDIA_PLAYER_CONTROLLER_STATE'][0]['runtimeMemberNames']
            required = ('PLAYER_CURRENT_ITEM', 'QUEUE_ITEM_ITEM', 'QUEUE_ITEM_ID', 'MEDIA_ITEM_GENRE_NAME',
                        'MEDIA_ITEM_DURATION', 'MEDIA_ITEM_TITLE', 'MEDIA_ITEM_SUBSCRIPTION_STORE_ID',
                        'MEDIA_ITEM_PERSISTENT_ID', 'MEDIA_ITEM_ARTIST_NAME')
            assert all(state.get(f'PLAYBACK_{member}_METHOD') for member in required), f'missing playback getters: {filename}'
        for point,targets in profile['hookTargets'].items():
            for target in targets:
                target_count += 1
                assert target['className'] and target['contractId'] == point
                assert target['resolutionPolicy'] in ('legacy-reviewed-candidates','exact-required','reviewed-fallback')
                if target['parameterTypeNames'] is not None and target['parameterCount'] is not None:
                    assert len(target['parameterTypeNames']) == target['parameterCount']
        baseline_path = ROOT/'host-applemusic/src/test/resources/baseline'/filename
        assert profile['chrome']['resources'] and profile['settings']['fragmentClass']
        assert len(profile['legacyFirstMatchExceptions']) == len(set(profile['legacyFirstMatchExceptions']))
        if not baseline_path.is_file():
            assert profile.get('ambiguityPolicy', 'reject-ambiguous') == 'reject-ambiguous'
            assert not profile.get('legacyFirstMatchExceptions'), 'new profiles cannot inherit first-match exceptions'
            for target_list in profile['hookTargets'].values():
                assert all(not target['allowFirstMatch'] for target in target_list), 'new profiles must reject ambiguous members'
            for symbol, contract in profile['indexed'].get('methodContracts', {}).items():
                assert symbol and contract['owner'] and contract['name'] and contract['returns']
                assert isinstance(contract['static'], bool) and isinstance(contract['parameters'], list)
                assert all(isinstance(value, str) and value for value in contract['parameters'])
            for symbol, contract in profile['indexed'].get('fieldContracts', {}).items():
                assert symbol and all(contract[key] for key in ('owner', 'name', 'type'))
        if baseline_path.is_file():
            baseline = json.loads(baseline_path.read_text(encoding='utf-8'))
            indexed = baseline['indexed']
            if not legacy_lyrics:
                for group, roles in RETIRED_NATIVE_LYRIC_INDEXED_ROLES.items():
                    for role in roles:
                        indexed.get(group, {}).pop(role, None)
            assert profile['indexed'] == indexed, f'indexed baseline drift: {filename}'
            for point,targets in baseline['hookTargets'].items():
                current = profile['hookTargets'][point]
                assert len(current) == len(targets), f'candidate count drift: {filename}/{point}'
                for old,new in zip(targets,current):
                    assert all(new[key] == value for key,value in old.items()), f'target/order drift: {filename}/{point}'
    print(f'PASS: {len(tuples)} exact profiles, {target_count} targets; frozen indexed/HLE data and candidate order preserved')

def verify_auto_mix_contract():
    contract = json.loads((DIRECTORY/'auto-mix-v1.json').read_text(encoding='utf-8'))
    fetch = contract['analysisFetch']
    index = json.loads((DIRECTORY/'index.json').read_text(encoding='utf-8'))
    enabled = []
    for filename in index['profiles']:
        profile = json.loads((DIRECTORY/filename).read_text(encoding='utf-8'))
        if profile['family'] == 'fragment-content' and profile['productionEnabled'] and profile['versionCode'] >= 1614:
            assert profile.get('autoMix') == 1, f'missing AutoMix contract: {filename}'
        if profile.get('autoMix') == 1:
            enabled.append(profile)
    assert fetch['builds'].keys() == {str(profile['versionCode']) for profile in enabled}
    progress = contract['progressUi']
    assert all(progress[role] for role in ('seekBarClass', 'qualityTextClass', 'coverImageClass'))
    assert set(progress['resources']) == {
        'player', 'controls', 'seek_bar_controls', 'progress', 'trackHeight',
        'qualityPill', 'qualityText', 'qualityIconOnly', 'coverContainer', 'coverCard', 'coverImage', 'coverVideo'}
    for profile in enabled:
        assert set(progress['paneMethods'].values()) <= profile['fragmentDualPane']['methods'].keys()
        for role, recovery in (('coverContainer', 'containerId'), ('coverCard', 'cardId'), ('coverImage', 'imageId')):
            assert progress['resources'][role] == profile['playerRecovery'][recovery]
        assert progress['resources']['coverVideo'] == profile['fragmentTabletVideoHandoff']['surfaceResource']
    runtime = ROOT/'host-applemusic/src/main/java/dev/amenhancer/module/hook'
    source = '\n'.join((runtime/name).read_text(encoding='utf-8') for name in
                       ('AppleMusicAutoMixTarget.kt', 'AutoMixPcmEqualizer.kt', 'AutoMixProgressOverlay.kt',
                        'AutoMixQualityOverlay.kt', 'AutoMixCoverOverlay.kt'))
    assert set(re.findall(r'\bresource\("([A-Za-z_]+)", "(?:id|dimen)"\)', source)) == progress['resources'].keys()
    usages = {'methods': 'before|after|call|numbers|method', 'fields': 'read|write|field', 'constructors': 'constructor'}
    for variant in set(fetch['builds'].values()):
        for group, calls in usages.items():
            extra = fetch[variant].get(group, {})
            assert not contract[group].keys() & extra.keys()
            members = contract[group] | extra
            declared = members.keys() | (progress['paneMethods'].keys() if group == 'methods' else set())
            assert set(re.findall(r'\b(?:' + calls + r')\("([A-Za-z][A-Za-z0-9]*)"', source)) <= declared
            for role, member in members.items():
                assert member.get('owner'), (group, role)
                if group == 'fields':
                    assert member.get('name') and member.get('type'), role
                else:
                    assert isinstance(member.get('parameters'), list), role
                    if group == 'methods':
                        assert member.get('name') and member.get('returns') and isinstance(member['static'], bool), role

if __name__ == '__main__':
    main()
