#!/usr/bin/env python3
"""Validate packaged profile data for supported Apple Music builds without a device."""
from pathlib import Path
import json
import re

ROOT = Path(__file__).resolve().parents[1]
DIRECTORY = ROOT / 'host-applemusic/src/main/resources/host-profiles'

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
    'standalonePlayer.queueRemoval.methods': 'removeQueueItemWithId getSharePlayConnected',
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
    'standalonePlayer.titleNavigation.direct.methods': 'route',
    'standalonePlayer.titleNavigation.direct.constructors': 'artist album playlist',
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
        'createState readState writeState lockup lockupOverride miniPlayerMetadata removeBrowserListener '
        'mainPlayerMetadata removeGlobalPlayerListener'),
    'metadataPresentation.recycler.methods': 'bindingAdapterPosition notifyItemChanged',
    'metadataPresentation.epoxy.methods': 'buildModelsDispatch',
    'metadataPresentation.collection.methods': (
        'refreshState publishHeader publishFooter getData distinct trackTransform onCleared'),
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
        'lyrics-install-method metadata-to-playback-item-method '
        'player-metadata-publish-method '
        'settings-data-category-build '
        'media-entity-to-song-converter-method native-library-song-converter-method native-library-album-converter-method '
        'tablet-playback-media-browser '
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


def supported_profile(profile):
    # An explicit development profile uses the same APK contract before production is enabled.
    return profile.get('family') == 'fragment-content' and profile.get('versionCode', 0) >= 1614

def verify_player(profile):
    assert profile.get('autoMix') == 1, 'missing AutoMix contract'
    capabilities = profile['capabilities']
    if profile['productionEnabled']:
        assert capabilities.get('standalonePlayer') is True, 'missing standalonePlayer capability'
        assert capabilities.get('startupPagePrewarm') is True, 'missing startupPagePrewarm capability'
    sections = {}
    title_navigation = profile['standalonePlayer']['titleNavigation']
    for path, names in PLAYER_ROLES.items():
        if path == 'standalonePlayer.queueRemoval.methods' and 'queueRemoval' not in profile['standalonePlayer']:
            continue
        if path.startswith('retiredFragmentPane.') and 'retiredFragmentPane' not in profile:
            continue
        if path.startswith('standalonePlayer.titleNavigation.direct.') and 'direct' not in title_navigation:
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
        if parent in ('retiredFragmentPane', 'lyricsComponentPresentation', 'lyricResultSubmission',
                      'metadataPresentation', 'metadataPresentation.recycler', 'metadataPresentation.epoxy',
                      'metadataPresentation.collection', 'standalonePlayer.titleNavigation.direct'):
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
    if 'standalonePlayer.queueRemoval' in sections:
        removal = sections['standalonePlayer.queueRemoval']['methods']
        assert removal['removeQueueItemWithId'] == dict(
            owner='com.apple.android.music.playback.controller.MediaPlayerController',
            name='removeQueueItemWithId', parameters=['long'], returns='void', static=False, invocationOnly=True
        ), 'standalonePlayer.queueRemoval: invalid removal descriptor'
        assert removal['getSharePlayConnected'] == dict(
            owner='com.apple.android.music.viewmodel.PlayerActivityViewModel',
            name='getSharePlayConnected', parameters=[], returns='boolean', static=False
        ), 'standalonePlayer.queueRemoval: invalid SharePlay descriptor'
    if 'direct' in title_navigation:
        direct = title_navigation['direct']
        route = direct['methods']['route']
        item = 'com.apple.android.music.model.CollectionItemView'
        parameters = route['parameters']
        assert (len(parameters) == 4 and parameters[:3] == [item, 'android.view.View', 'int'] and
                parameters[3] not in {'boolean', 'byte', 'char', 'short', 'int', 'long', 'float', 'double', 'void'} and
                route['returns'] == 'void' and not route['static'] and route.get('invocationOnly') is True), (
            'standalonePlayer.titleNavigation.direct.methods.route: invalid navigation executor descriptor')
        for kind, constructor in direct['constructors'].items():
            assert constructor['parameters'] == [], f'standalonePlayer.titleNavigation.direct.constructors.{kind}: expected no arguments'
    for name, version in (('lyricsComponentPresentation', 2), ('lyricsComponentLocalClock', 1),
                          ('lyricResultSubmission', 1), ('lyricsMenu', 2), ('metadataPresentation', 1)):
        assert profile[name].get('contractVersion') == version, f'{name}: invalid contract version'
    presentation_methods = profile['metadataPresentation']['methods']
    lockup = presentation_methods['lockup']
    override = presentation_methods['lockupOverride']
    assert (override['name'], override['parameters'], override['returns'], override['static']) == (
        lockup['name'], lockup['parameters'], lockup['returns'], False
    ), 'metadataPresentation.methods.lockupOverride: must match the lockup instance signature'
    dispatch = profile['metadataPresentation']['epoxy']['methods']['buildModelsDispatch']
    assert (dispatch['name'], dispatch['parameters'], dispatch['returns'], dispatch['static']) == (
        'run', [], 'void', False
    ), 'metadataPresentation.epoxy.methods.buildModelsDispatch: expected instance run()'
    collection = profile['metadataPresentation']['collection']['methods']
    assert (collection['trackTransform']['name'], collection['trackTransform']['parameters'],
            collection['trackTransform']['returns'], collection['trackTransform']['static']) == (
        'emit', ['java.lang.Object', 'kotlin.coroutines.Continuation'], 'java.lang.Object', False
    ), 'metadataPresentation.collection.methods.trackTransform: invalid track transform collector'
    assert (collection['distinct']['parameters'], collection['distinct']['returns'],
            collection['distinct']['static']) == (['kotlin.Pair', 'kotlin.Pair'], 'boolean', True), (
        'metadataPresentation.collection.methods.distinct: expected static pair predicate'
    )
    album_converter = profile['indexed']['methodContracts']['native-library-album-converter-method']
    assert (album_converter['parameters'], album_converter['returns'], album_converter['static']) == (
        ['com.apple.android.medialibrary.javanative.medialibrary.svmodel.SVEntityNative$SVEntitySRef'],
        'com.apple.android.music.model.Album', True
    ), 'indexed.methodContracts.native-library-album-converter-method: invalid album conversion contract'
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
    assert set(profile['hookTargets']) == set(points), 'unexpected hookTargets keys'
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
        assert supported_profile(profile), f'{filename}: requires Apple Music 7.0.0 (1614) or newer'
        assert profile['verification']['version_code'] == str(key[2])
        assert 'autoMixProbeContract' not in profile
        if 'autoMix' in profile:
            assert profile['autoMix'] == 1 and key[2] >= 1614 and profile['productionEnabled'], filename
        if 'fragmentChrome' in profile:
            chrome = profile['fragmentChrome']
            for role, resource in chrome['phone']['resources'].items():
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
        if profile['productionEnabled']:
            try:
                verify_player(profile)
            except AssertionError as error:
                raise AssertionError(f'{filename}: {error}') from error
        for point,targets in profile['hookTargets'].items():
            for target in targets:
                target_count += 1
                assert target['className'] and target['contractId'] == point
                assert target['resolutionPolicy'] == 'exact-required'
                if target['parameterTypeNames'] is not None and target['parameterCount'] is not None:
                    assert len(target['parameterTypeNames']) == target['parameterCount']
        assert profile['settings']['fragmentClass']
        assert profile.get('ambiguityPolicy', 'reject-ambiguous') == 'reject-ambiguous'
        for target_list in profile['hookTargets'].values():
            assert all(not target['allowFirstMatch'] for target in target_list), 'new profiles must reject ambiguous members'
        for symbol, contract in profile['indexed'].get('methodContracts', {}).items():
            assert symbol and contract['owner'] and contract['name'] and contract['returns']
            assert isinstance(contract['static'], bool) and isinstance(contract['parameters'], list)
            assert all(isinstance(value, str) and value for value in contract['parameters'])
        for symbol, contract in profile['indexed'].get('fieldContracts', {}).items():
            assert symbol and all(contract[key] for key in ('owner', 'name', 'type'))
    print(f'PASS: {len(tuples)} exact profiles, {target_count} exact HLE targets')

def verify_auto_mix_contract():
    contract = json.loads((DIRECTORY/'auto-mix-v1.json').read_text(encoding='utf-8'))
    assert 'analysisFetch' not in contract, 'retired analysisFetch block must be removed'
    index = json.loads((DIRECTORY/'index.json').read_text(encoding='utf-8'))
    for filename in index['profiles']:
        profile = json.loads((DIRECTORY/filename).read_text(encoding='utf-8'))
        if profile['productionEnabled']:
            assert profile.get('autoMix') == 1, f'missing AutoMix contract: {filename}'
    runtime = ROOT/'host-applemusic/src/main/java/dev/amenhancer/module/hook'
    source = '\n'.join((runtime/name).read_text(encoding='utf-8') for name in
                       ('AppleMusicAutoMixTarget.kt', 'AutoMixDeckAudioProcessor.kt'))
    usages = {'methods': 'before|after|call|numbers|method', 'fields': 'read|write|field', 'constructors': 'constructor'}
    for group, calls in usages.items():
        members = contract[group]
        used = set(re.findall(r'\b(?:' + calls + r')\("([A-Za-z][A-Za-z0-9]*)"', source))
        assert used <= members.keys(), f'{group}: unknown roles {sorted(used - members.keys())}'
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
