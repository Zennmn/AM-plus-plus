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

# Shared with the APK verifier. Names are semantic roles, never obfuscated host names.
PLAYER_ROLES = {
    'standalonePlayer.methods': (
        'getCurrentItem canEditPlaybackQueue moveQueueItemWithId getAllQueueItems '
        'getContinuousPlaybackState canSetContinuousPlaybackMode setContinuousPlaybackState '
        'lyricPreferences readLyricPreference getQueueItems getPlaybackQueueIndex '
        'getPlaybackQueueItemCount canSkipToQueueItem skipToQueueItemWithId canSkipToNextItem '
        'canSkipToPreviousItem skipToNextItem skipToPreviousItem play getItem getPlaybackQueueId '
        'isInQueueSection getTitle getAlbumTitle getArtistName getArtworkUrl getArtworkBackgroundColor '
        'getReportingAdamId getSubscriptionStoreId getPersistentId isFromContinuousPlayback getMediaType '
        'isMediaKindVideo hasVideo getDuration getCurrentPosition isPlaying playWhenReady '
        'getPlaybackState seekTo pause resume extras metadata readPlaybackFormat getBitDepth '
        'getSampleRate getCodecMimeType capability event onCreate onDestroy favorite more getLikeState '
        'title artist album storeId persistentId submitBitmap load back backStart backProgress backCancel '
        'requestState library libraryReady itemQueueId initialize selectPane motionStateToTop '
        'motionSyncProgress motionSyncState settleSheet touchIntercept touchEvent nestedStart '
        'nestedPreScroll nestedStop dragState libraryArtwork canFavorite setLikeState artworkView'),
    'standalonePlayer.fields': (
        'translationKey lyricDisplayKey lyricDisplayDefault pronunciationKey metadataExtras eventName '
        'manager handler controller song container actions coverModel backOwner pane backProgressValue '
        'dragHelper dragScroller settleHelper settleRunning settleRunnable artworkLimit'),
    'standalonePlayer.constructors': 'artworkBuilder artworkDecoder',
    'standalonePlayer.vocalAttenuation.methods': 'sendCustomCommand',
    'standalonePlayer.vocalAttenuation.constructors': 'customCommand',
    'standalonePlayer.actionSheet.methods': (
        'refresh refreshResult subscribe present show stateSaved add maxLifecycle commitNow buildMenu '
        'dataSource count item click enabled cancelSubscription cancelTimerSubscription initialState '
        'createView'),
    'standalonePlayer.actionSheet.fields': (
        'viewModel executor actions icon reorderingAllowed timerSubscription owner'),
    'standalonePlayer.actionSheet.constructors': 'transaction savedState',
    'standalonePlayer.musicVideo.methods': (
        'setVideoOutputSurface getVideoWidth getVideoHeight getVideoPixelAspectRatio getVideoDisplay '
        'fullScreenStop'),
    'standalonePlayer.musicVideo.fields': 'controllerHandler',
    'standalonePlayer.editorialVideo.methods': (
        'mediaVideos songVideos selectUrl flavorTitle videoUrl previewImage previewColor motionEnabled '
        'reduceMotion canLoadContent registry attach detach'),
    'standalonePlayer.editorialVideo.fields': 'listenerRegistry',
    'standalonePlayer.editorialVideo.constructors': 'network',
    'standalonePlayer.titleNavigation.methods': 'open',
    'standalonePlayer.titleNavigation.fields': 'pendingAction',
    'standalonePlayer.explicitContent.methods': 'isExplicitContent',
    'standalonePlayer.audioQualitySettings.methods': 'open',
    'standalonePlayer.lyrics.methods': (
        'activity store factory extras kClass model language modelLanguage setLanguage createLoad '
        'resumeLoad'),
    'standalonePlayer.lyrics.constructors': 'provider',
    'lyricResultSubmission.methods': 'resultSet resultPost loadLyrics pointerGet pointerAdamId clear',
    'lyricResultSubmission.fields': 'lyricsResult',
    'lyricsComponentPresentation.methods': 'setTranslationPreference setPronunciationPreference',
    'lyricsComponentLocalClock.methods': 'routeExtras positionUs',
    'lyricsComponentLocalClock.fields': 'positionSupplier',
    'lyricPronunciation.methods': 'requestLyrics',
    'fragmentChrome.members.methods': (
        'renderTab navigationViewModel kindId kindLabel kindIcon invokeCallback slide progress playerOf '
        'libraryViewModel libraryTitle drawerOf drawerOpen selectMenuItem miniMargins blurDraw '
        'getActivity createView viewCreated destroyView getView selectedTab navigationTabs liveDataValue '
        'navigationMenu navigationSelected navigationSelect drawerMenu expandedSheetTop settleSheet '
        'refreshCollapsedOffset writePeek browser currentItem accountReady miniVisible activityTouch'),
    'fragmentChrome.members.fields': (
        'modelKind slidePlayer playerBehavior behaviorState playerSlide slideProgress menuListener '
        'collapsedSheetTop peek autoPeek contentBackdropNode'),
    'startupPagePrewarm.members.methods': (
        'viewCreated destroyView activity view childManager resumed viewModel tabs value selectedTab '
        'kindLabel kindId menu selectedId tabletMenu find stateSaved arguments add hide onCommit commit '
        'tag hidden parent observePlayContext containerView libraryViewCreated notifyEvent'),
    'startupPagePrewarm.members.fields': 'modelKind primary reordering',
    'startupPagePrewarm.members.constructors': 'container transaction',
    'metadataPresentation.methods': (
        'createState readState writeState entityType lockup roomPrepare pagedRow pagedRebuild'),
    'metadataPresentation.fields': 'searchSongRow searchGridRow',
    'settings.members.methods': 'preferenceItems compose',
    'retiredFragmentPane.methods': 'createView childManager findFragment fragmentId tagAccessor remove',
    'retiredFragmentPane.constructors': 'transaction',
    'standalonePlayer.resources': 'root coordinator mini artwork artworkRadius',
    'fragmentChrome.resources': (
        'topNavigation bottomNavigation topNavigationBlur bottomNavigationBlur backdropSource playerSheet '
        'miniContent miniTouchPanel miniBlur playerRoot playerContent drawerNavigation playerBackground '
        'playerMotion'),
    'fragmentChrome.phone.resources': (
        'BACKGROUND_LAYERS COLOR_PRIMARY MINI_PLAYER MINI_PLAYER_CONTENT MINI_PLAYER_NEXT_BTN '
        'MINI_PLAYER_PLAY_BTN MINI_PLAYER_TOUCH_PANEL MINIPLAYER_HEIGHT MOTION_SWITCHER '
        'NAVIGATION_TABS_HEIGHT PLAYER_FRAGMENTS_HOST PLAYER_ROOT PLAYER_SHEET_CONTAINER SHADOW_HEIGHT '
        'VIDEO_SURFACE_CONTAINER BOTTOM_NAVIGATION NAVIGATION_HOST_GROUP NAVIGATION_TABS_DIVIDER'),
    'indexed.fieldContracts': (
        'lyrics-current-item-field tablet-playback-main-state tablet-playback-mode-blocked '
        'tablet-playback-controller-backend'),
    'indexed.methodContracts': (
        'lyrics-install-method lyrics-item-update-method metadata-to-playback-item-method '
        'player-metadata-publish-method editorial-video-url-selector '
        'settings-data-category-build media-api-language-param-method '
        'media-entity-to-song-converter-method native-library-song-converter-method '
        'native-library-album-converter-method player-action-sheet-method metadata-fragment-resume-method '
        'metadata-fragment-pause-method media-entity-get-title-method media-entity-get-attributes-method '
        'media-entity-get-short-name-method song-get-short-name-method attributes-get-short-name-method '
        'attributes-get-name-method attributes-get-artist-name-method attributes-set-artist-name-method '
        'attributes-get-album-name-method attributes-set-album-name-method tablet-playback-media-browser '
        'tablet-playback-get-shuffle tablet-playback-set-shuffle tablet-playback-get-repeat '
        'tablet-playback-set-repeat tablet-playback-command-available tablet-playback-application-looper '
        'tablet-playback-backend-connected'),
    'standalonePlayer.actionSheet': 'refreshError containerResult containerError resources',
    'standalonePlayer.actionSheet.resources': 'albumLabel',
    'standalonePlayer.audioQualitySettings': 'activity resources',
    'standalonePlayer.audioQualitySettings.resources': 'destination',
    'standalonePlayer.musicVideo': 'fullScreenActivity enterAnimation exitAnimation requestCode',
    'startupPagePrewarm': (
        'hostResource navigationResource tabletNavigationResource tabArgumentKey titleArgumentKey '
        'priorityTab libraryToolbarResetEvent'),
    'fragmentChrome': 'activityClass playerClass contentClass tablet phone accentColor',
    'fragmentChrome.tablet': 'miniBottomGapDimension miniMarginsOwner miniMarginsMethod startup',
    'fragmentChrome.phone': 'drawerQualifier behavior presentation views',
    'indexed.classes': (
        'LYRICS_VIEW_MODEL LYRICS_FRAGMENT LYRICS_CURRENT_ITEM_FIELD PLAYER_METADATA_HUB '
        'METADATA_TO_ITEM_CONVERTER SONG_INFO_PTR TTML_PARSER_NATIVE SONG_INFO_NATIVE'),
    'lyricsMenu.resources': 'endIcon',
}


def modern_profile(profile):
    # An explicit development profile uses the same APK contract before production is enabled.
    return profile.get('family') == 'fragment-content' and profile.get('versionCode', 0) >= 1614


def uses_legacy_lyrics(profile):
    return not modern_profile(profile) and (profile.get('family') == 'legacy-activity' or 'lyricsComponent' not in profile)


def verify_player(profile):
    assert profile.get('autoMix') == 1, 'missing AutoMix contract'
    capabilities = profile['capabilities']
    if profile['productionEnabled']:
        assert capabilities.get('standalonePlayer') is True, 'missing standalonePlayer capability'
        assert capabilities.get('startupPagePrewarm') is True, 'missing startupPagePrewarm capability'
    assert not capabilities.get('playerRecovery'), 'retired playerRecovery capability'
    retired = {'fragmentDualPane', 'fragmentLyricsRuntime', 'fragmentKaraokeWidth', 'fragmentTabletVideoHandoff',
               'playerRecovery', 'lyricsComponent', 'lyricsDirectEntry'}
    assert retired.isdisjoint(profile), f'retired player sections: {retired.intersection(profile)}'
    # Historical readers enumerate these arrays across all profiles, including new ones.
    for key in ('gradientEdges', 'lyricsFields'):
        assert isinstance(profile.get('layoutVariants', {}).get(key), list), f'layoutVariants.{key}'
    sections = {}
    for path, names in PLAYER_ROLES.items():
        if path.startswith('retiredFragmentPane.') and 'retiredFragmentPane' not in profile:
            continue
        data = profile
        for key in path.split('.'):
            section = data
            assert isinstance(data.get(key), dict), f'{path}: missing inventory'
            data = data[key]
        missing = set(names.split()) - data.keys()
        assert not missing, f'{path}: missing {sorted(missing)}'
        parent, _, group = path.rpartition('.')
        if group not in ('methods', 'fields', 'constructors'):
            assert all(data[key] for key in names.split()), f'{path}: empty role'
            continue
        if parent in ('retiredFragmentPane', 'lyricsComponentPresentation', 'lyricResultSubmission'):
            assert set(data) == set(names.split()), f'{path}: unexpected role'
        for role, member in data.items():
            label = f'{path}.{role}'
            assert member.get('owner'), label
            if group == 'fields':
                assert member.get('name') and member.get('type'), label
            else:
                assert isinstance(member.get('parameters'), list), label
                assert all(isinstance(t, str) and t for t in member['parameters']), label
                if group == 'methods':
                    assert member.get('name') and member.get('returns') and isinstance(member.get('static'), bool), label
        if parent.startswith('standalonePlayer') or parent == 'retiredFragmentPane':
            sections[parent] = section
    for name, version in (('lyricsComponentPresentation', 2), ('lyricsComponentLocalClock', 1),
                          ('lyricResultSubmission', 1), ('lyricsMenu', 2), ('metadataPresentation', 1)):
        assert profile[name].get('contractVersion') == version, f'{name}: invalid contract version'
    assert profile['startupPagePrewarm'].get('schemaVersion') == 1, 'startupPagePrewarm.schemaVersion'
    assert isinstance(profile['standalonePlayer'].get('dolbyAudio'), bool), 'standalonePlayer.dolbyAudio'
    lyrics = sections['standalonePlayer.lyrics']
    vm = profile['indexed']['classes']['LYRICS_VIEW_MODEL']
    assert lyrics.get('defaultKey') == 'androidx.lifecycle.ViewModelProvider.DefaultKey:' + vm, 'lyrics.defaultKey'
    k_class = lyrics['methods']['kClass']
    assert set(lyrics['methods']['model']['parameters']) == {'java.lang.String', k_class['returns']}, 'lyrics.model'
    if not k_class['static']:
        factory = lyrics.get('fields', {}).get('reflectionFactory', {})
        assert factory.get('static') and factory.get('type') == k_class['owner'], 'lyrics.reflectionFactory'
    prewarm = profile['startupPagePrewarm']['members']
    if prewarm['methods']['observePlayContext']['returns'] == 'java.lang.Object':
        required = {'playContextOwner', 'playContextUnit', 'playContextStarted', 'playContextOneShot'}
        assert required <= prewarm['fields'].keys(), 'observePlayContext'
    for name in ('lyricsComponentPresentation', 'lyricsMenu'):
        assert not {'fields', 'constructors', 'pronunciationLayout'}.intersection(profile[name]), name
    assert 'methods' not in profile['lyricsMenu'] and set(profile['lyricsMenu']['resources']) == {'endIcon'}, 'lyricsMenu'
    for setter in profile['lyricsComponentPresentation']['methods'].values():
        assert setter['static'] and setter['parameters'] == ['boolean'] and setter['returns'] == 'void', 'annotation setter'
    # The HLE loader calls getJSONArray even for hook points with no targets.
    source = ROOT / 'host-applemusic/src/main/java/io/github/proify/lyricon/amprovider/xposed/AppleMusicHookProfiles.kt'
    enum = source.read_text(encoding='utf-8').split('enum class AppleMusicHookPoint {', 1)[1].split('}', 1)[0]
    points = re.findall(r'(?m)^\s*([A-Z][A-Z_0-9]*),?\s*$', enum)
    assert points, 'missing AppleMusicHookPoint inventory'
    for point in points:
        assert isinstance(profile['hookTargets'].get(point), list), f'hookTargets.{point}: missing array'
    return sections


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
        legacy_lyrics = uses_legacy_lyrics(profile)
        if modern_profile(profile) and profile['productionEnabled']:
            try:
                verify_player(profile)
            except AssertionError as error:
                raise AssertionError(f'{filename}: {error}') from error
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
        if modern_profile(profile) and profile['productionEnabled']:
            assert profile.get('autoMix') == 1, f'missing AutoMix contract: {filename}'
        if profile.get('autoMix') == 1:
            enabled.append(profile)
    assert fetch['builds'].keys() == {str(profile['versionCode']) for profile in enabled}
    runtime = ROOT/'host-applemusic/src/main/java/dev/amenhancer/module/hook'
    source = '\n'.join((runtime/name).read_text(encoding='utf-8') for name in
                       ('AppleMusicAutoMixTarget.kt', 'AutoMixPcmEqualizer.kt'))
    # Only the historical overlay registers these pane callbacks.
    overlay = {'progressCreate', 'progressDestroy', 'progressPaneCreated', 'progressPaneParent'}
    usages = {'methods': 'before|after|call|numbers|method', 'fields': 'read|write|field', 'constructors': 'constructor'}
    for variant in set(fetch['builds'].values()):
        for group, calls in usages.items():
            extra = fetch[variant].get(group, {})
            assert not contract[group].keys() & extra.keys()
            members = contract[group] | extra
            used = set(re.findall(r'\b(?:' + calls + r')\("([A-Za-z][A-Za-z0-9]*)"', source))
            assert used - (overlay if group == 'methods' else set()) <= members.keys()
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
