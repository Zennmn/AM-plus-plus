"""Read-only verification of the exact AM++ host profiles against a user-supplied package.

Every check below is an evidence claim taken from the adaptation record: the DEX class name, the
complete method signature (owner, static/instance descriptor and return type) and, where the
adaptation pinned one, the field name or instruction sequence. No APK code is executed and no
file is written.

Usage:
    python scripts/verify-host-profile.py apple-music-6-5-3.xapk \
        --version-name 6.5.3 --version-code 1599 --glass
"""
import argparse
import io
import json
import re
import struct
import sys
import zipfile
import importlib.util
from contextlib import ExitStack
from pathlib import Path
from xml.etree.ElementTree import ParseError

_manifest_spec = importlib.util.spec_from_file_location('android_manifest',Path(__file__).with_name('android-package-manifest.py'))
_manifest_module = importlib.util.module_from_spec(_manifest_spec)
_manifest_spec.loader.exec_module(_manifest_module)


def _uleb(data, offset):
    value = 0
    for shift in range(0, 35, 7):
        byte = data[offset]
        offset += 1
        value |= (byte & 127) << shift
        if not byte & 128:
            return value, offset
    raise ValueError("Invalid ULEB128")


# DEX instruction widths in 16-bit code units. Unlisted opcodes use one code unit.
DEX_WIDTHS = {
    **dict.fromkeys((0x02, 0x05, 0x08, 0x13, 0x15, 0x16, 0x19, 0x1a, 0x1c, 0x1f, 0x20,
                     0x22, 0x23, 0x29, *range(0x2d, 0x3e), *range(0x44, 0x6e),
                     *range(0x90, 0xb0), *range(0xd0, 0xe3), 0xfe, 0xff), 2),
    **dict.fromkeys((0x03, 0x06, 0x09, 0x14, 0x17, 0x1b, 0x24, 0x25, 0x26, 0x2a, 0x2b, 0x2c,
                     *range(0x6e, 0x73), *range(0x74, 0x79), 0xfc, 0xfd), 3),
    0xfa: 4, 0xfb: 4, 0x18: 5,
}


def dex_instructions(data, code_offset):
    size = struct.unpack_from('<I', data, code_offset + 12)[0]
    words = struct.unpack_from(f'<{size}H', data, code_offset + 16)
    offset = 0
    while offset < size:
        word = words[offset]
        if word == 0x0100:  # packed-switch payload
            width = 4 + 2 * words[offset + 1]
        elif word == 0x0200:  # sparse-switch payload
            width = 2 + 4 * words[offset + 1]
        elif word == 0x0300:  # fill-array-data payload
            elements = words[offset + 2] | (words[offset + 3] << 16)
            width = 4 + (elements * words[offset + 1] + 1) // 2
        else:
            width = DEX_WIDTHS.get(word & 0xff, 1)
        yield words[offset:offset + width]
        offset += width


def dex_classes(data, code_owners=()):
    """Return class descriptors, inherited interfaces, methods and fields."""
    if not data.startswith(b"dex\n"):
        raise ValueError("Not a DEX file")

    def u32(offset):
        return struct.unpack_from("<I", data, offset)[0]

    def u16(offset):
        return struct.unpack_from("<H", data, offset)[0]

    strings = []
    for i in range(u32(56)):
        _, offset = _uleb(data, u32(u32(60) + 4 * i))
        strings.append(data[offset:data.index(0, offset)].decode("utf8", errors="replace"))
    types = [strings[u32(u32(68) + 4 * i)] for i in range(u32(64))]
    protos = []
    for i in range(u32(72)):
        base = u32(76) + i * 12
        parameters = u32(base + 8)
        params = "" if not parameters else "".join(
            types[u16(parameters + 4 + j * 2)] for j in range(u32(parameters))
        )
        protos.append("(" + params + ")" + types[u32(base + 4)])
    field_defs = []
    for i in range(u32(80)):
        owner_idx, type_idx, name_idx = struct.unpack_from("<HHI", data, u32(84) + i * 8)
        field_defs.append((types[owner_idx], strings[name_idx], types[type_idx]))
    method_defs = []
    for i in range(u32(88)):
        owner_idx, proto_idx, name_idx = struct.unpack_from("<HHI", data, u32(92) + i * 8)
        method_defs.append((types[owner_idx], strings[name_idx] + protos[proto_idx]))
    classes = {}
    for i in range(u32(96)):
        base = u32(100) + i * 32
        class_name = types[u32(base)]
        superclass = u32(base + 8)
        interfaces_offset = u32(base + 12)
        interfaces = [] if not interfaces_offset else [
            types[u16(interfaces_offset + 4 + 2 * j)] for j in range(u32(interfaces_offset))
        ]
        offset = u32(base + 24)
        methods = set()
        fields = {}
        method_access = {}
        field_access = {}
        code = {}
        if offset:
            counts = []
            for _ in range(4):
                count, offset = _uleb(data, offset)
                counts.append(count)
            for section in counts[:2]:
                index = 0
                for _ in range(section):
                    delta, offset = _uleb(data, offset)
                    index += delta
                    flags, offset = _uleb(data, offset)
                    _, name, field_type = field_defs[index]
                    fields[name] = field_type
                    field_access[name] = flags
            for section in counts[2:]:
                index = 0
                for _ in range(section):
                    delta, offset = _uleb(data, offset)
                    index += delta
                    flags, offset = _uleb(data, offset)
                    code_offset, offset = _uleb(data, offset)
                    _, signature = method_defs[index]
                    methods.add(signature)
                    method_access[signature] = flags
                    if code_offset and class_name in code_owners:
                        code[signature] = list(dex_instructions(data, code_offset))
        classes[class_name] = {
            "super": types[superclass] if superclass != 0xFFFFFFFF else None,
            "interfaces": interfaces,
            "methods": methods,
            "fields": fields,
            "method_access": method_access,
            "field_access": field_access,
        }
        if code:
            classes[class_name].update(code=code, method_refs=method_defs, field_refs=field_defs)
    return classes


PROFILE_DIRECTORY = Path(__file__).resolve().parents[1] / "host-applemusic/src/main/resources/host-profiles"


def load_profiles():
    index = json.loads((PROFILE_DIRECTORY / "index.json").read_text(encoding="utf-8"))
    profiles = {}
    for filename in index["profiles"]:
        data = json.loads((PROFILE_DIRECTORY / filename).read_text(encoding="utf-8"))
        if data["productionEnabled"]:
            profiles[(data["versionName"], str(data["versionCode"]))] = data["verification"]
    return profiles


PROFILES = load_profiles()
CATALOG_QUERY_SHAPE = "(Ljava/lang/String;Ljava/util/Map;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"


def find_method(classes, owner, signature):
    current = owner
    while current in classes:
        if signature in classes[current]["methods"]:
            return current
        current = classes[current]["super"]
    return None


def collection_roles(document):
    return {target['runtimeMemberNames']['COLLECTION_RUNTIME_ROLE']: target
            for target in document['hookTargets'].get('COLLECTION_SURFACE_CLASSES', ())}


def class_descriptor(name):
    return 'L' + name.replace('.', '/') + ';'


def opcode(instruction):
    return instruction[0] & 0xff


def virtual_call(native, instruction):
    if opcode(instruction) in (0x6e, 0x74):  # invoke-virtual[/range]
        return native['method_refs'][instruction[1]]
    return '', ''


def playlist_artist_fields(controller, row_owners):
    artist_getter = ('Lcom/apple/android/music/mediaapi/models/internals/Attributes;',
                     'getArtistName()Ljava/lang/String;')
    for body in controller.get('code', {}).values():
        for i, call in enumerate(body[:-2]):
            if virtual_call(controller, call) != artist_getter or opcode(body[i + 1]) != 0x0c:
                continue  # move-result-object
            artist_register = body[i + 1][0] >> 8
            # The result may be null-checked and guarded by Epoxy's mutation check before the store.
            for instruction in body[i + 2:i + 5]:
                is_null_check = opcode(instruction) == 0x38 and instruction[0] >> 8 == artist_register
                is_mutation_check = virtual_call(controller, instruction)[1].endswith('()V')
                if is_null_check or is_mutation_check:
                    continue
                if opcode(instruction) == 0x5b and ((instruction[0] >> 8) & 0xf) == artist_register:
                    owner, field, field_type = controller['field_refs'][instruction[1]]
                    if owner in row_owners and field_type == 'Ljava/lang/String;':
                        yield field
                break


def opens_start_drawer(native, owner, method):
    code = native.get('code', {})
    body = code.get(method + '()V', ())
    # Both open and close look up START (0x00800003). Require the delegate that sets OPENING.
    if not any(opcode(instruction) == 0x14 and instruction[1:] == (0x0003, 0x0080) for instruction in body):
        return False
    calls = [virtual_call(native, instruction) for instruction in body]
    if not any(callee == owner and signature.endswith('(I)Landroid/view/View;') for callee, signature in calls):
        return False
    for callee, signature in calls:
        if callee != owner or not signature.endswith('(Landroid/view/View;)V'):
            continue
        delegate = code.get(signature, ())
        for flag, store in zip(delegate, delegate[1:]):
            # or-int/lit8 OPENING (2), followed by iput to DrawerLayout.LayoutParams.
            if opcode(flag) == 0xde and flag[1] >> 8 == 2 and opcode(store) == 0x59:
                params, _, field_type = native['field_refs'][store[1]]
                same_register = flag[0] >> 8 == ((store[0] >> 8) & 0xf)
                if same_register and params.startswith(owner[:-1] + '$') and field_type == 'I':
                    return True
    return False


def verify_playlist_and_drawer_contracts(document, classes, failures):
    checks = 0
    roles = collection_roles(document)
    if 'playlist_row_model' in roles:
        checks += 1
        row = roles['playlist_row_model']
        owner = class_descriptor(row['className'])
        row_owners = set()
        while owner in classes:
            row_owners.add(owner)
            owner = classes[owner]['super']
        controller = class_descriptor(roles['playlist_controller']['className'])
        fields = set(playlist_artist_fields(classes.get(controller, {}), row_owners))
        mapped = row['runtimeMemberNames'].get('COLLECTION_PLAYLIST_SUBTITLE_FIELD')
        if fields != {mapped}:
            failures.append(f'COLLECTION_PLAYLIST_SUBTITLE_FIELD: {mapped!r} does not match '
                            f'getArtistName stores {sorted(fields)}')
    if 'fragmentChrome' in document:
        checks += 1
        opening = document['fragmentChrome']['members']['methods']['drawerOpen']
        owner = class_descriptor(opening['owner'])
        if not opens_start_drawer(classes.get(owner, {}), owner, opening['name']):
            failures.append(f"fragmentChrome.drawerOpen: {opening['name']}() does not open the START drawer")
    return checks


def verify_library_refresh(document, classes, failures):
    """Resolve the indirect members used by the two independent Library refresh hooks."""
    if document['versionCode'] < 1614:
        return 0
    targets = document['hookTargets']
    checks = 0
    for target in targets.get('COMPOSE_NEVER_EQUAL_POLICY', ()):
        checks += 1
        owner = class_descriptor(target['className'])
        name = target['runtimeMemberNames'].get('LIBRARY_COMPOSE_NEVER_EQUAL_POLICY_FIELD')
        native = classes.get(owner, {})
        candidates = [field for field, kind in native.get('fields', {}).items()
                      if kind == owner and native['field_access'][field] & 8
                      and (name is None or name == field)]
        if len(candidates) != 1:
            failures.append(f'NeverEqualPolicy: {owner} expected one static instance for {name!r}, got {candidates}')

    roles = {t['runtimeMemberNames']['DATA_BINDING_RUNTIME_ROLE']: t
             for t in targets.get('DATA_BINDING_RUNTIME_CLASSES', ())}
    if roles:
        binding = roles['binding']
        owner = class_descriptor(binding['className'])
        observable = class_descriptor(roles['observable']['className'])
        for role, proto in (('REGISTRATION', f'(I{observable})V'), ('INVALIDATE', '()V'),
                            ('EXECUTE', '()V'), ('SET_VARIABLE', '(ILjava/lang/Object;)Z')):
            checks += 1
            key = f'DATA_BINDING_{role}_METHOD'
            signature = binding['runtimeMemberNames'].get(key, '') + proto
            declaring = find_method(classes, owner, signature)
            if not declaring or classes[declaring]['method_access'][signature] & 8:
                failures.append(f'{key}: missing instance method {owner}->{signature}')
    return checks


def host_resources(document):
    chrome = document.get('fragmentChrome', {})
    phone = chrome.get('phone', {})
    groups = [('chrome', document['chrome']['resources'])]
    if 'fragmentChrome' in document:
        groups.append(('fragmentChrome.phone', phone['resources']))
    for section, group in groups:
        for role, entry in group.items():
            yield f'{section}.resources.{role}', entry['type'], entry['name']

    if document['family'] != 'fragment-content' or document['versionCode'] < 1614:
        return

    dual = document.get('fragmentDualPane', {})
    song = dual.get('songLayout', {})
    for section, group, kind in (
        ('fragmentChrome.resources', chrome.get('resources', {}), 'id'),
        ('fragmentDualPane.resources', dual.get('resources', {}), 'id'),
        ('fragmentDualPane.songLayout.resources', song.get('resources', {}), 'id'),
        ('fragmentDualPane.songLayout.dimensions', song.get('dimensions', {}), 'dimen'),
    ):
        for role, name in group.items():
            yield f'{section}.{role}', kind, name

    menu = document.get('lyricsMenu', {}).get('resources', {})
    for section, group, kind, roles in (
        ('fragmentChrome', chrome, 'color', ('accentColor',)),
        ('fragmentChrome.phone', phone, 'bool', ('drawerQualifier',)),
        ('fragmentChrome.phone.presentation', phone.get('presentation', {}), 'id', ('buttons',)),
        ('fragmentChrome.tablet', chrome.get('tablet', {}), 'dimen', ('miniBottomGapDimension',)),
        ('playerRecovery', document.get('playerRecovery', {}), 'id',
         ('containerId', 'cardId', 'imageId', 'backgroundId')),
        ('fragmentTabletVideoHandoff', document.get('fragmentTabletVideoHandoff', {}), 'id',
         ('surfaceResource', 'imageResource')),
        ('startupPagePrewarm', document.get('startupPagePrewarm', {}), 'id',
         ('hostResource', 'navigationResource', 'tabletNavigationResource')),
        ('lyricsMenu.resources', menu, 'layout', ('rowLayout',)),
        ('lyricsMenu.resources', menu, 'drawable', ('endIcon', 'separator')),
    ):
        for role in roles:
            if role in group:
                yield f'{section}.{role}', kind, group[role]

    if document.get('autoMix') == 1 and document['productionEnabled']:
        contract = json.loads((PROFILE_DIRECTORY / 'auto-mix-v1.json').read_text(encoding='utf-8'))
        for role, name in contract['progressUi']['resources'].items():
            yield f'autoMix.progressUi.resources.{role}', 'dimen' if role == 'trackHeight' else 'id', name


def verify_resource_dump(document, dump, failures):
    resources = set(re.findall(r'\bresource 0x[\da-fA-F]+\s+(\w+)/(\S+)', dump))
    checks = 0
    for path, kind, name in host_resources(document):
        checks += 1
        if (kind, name) not in resources:
            failures.append(f'missing resource {path}: {kind}/{name}')
    return checks


def verify_fragment_contracts(document, classes, failures):
    """Cover declared helper/binding/constructor dependencies as well as indexed hooks."""
    if document.get('family') != 'fragment-content':
        return 0
    primitive = {'void': 'V', 'int': 'I', 'long': 'J', 'float': 'F', 'boolean': 'Z',
                 'double': 'D', 'byte': 'B', 'short': 'S', 'char': 'C'}
    def descriptor(name):
        return primitive.get(name, name.replace('.', '/') if name.startswith('[')
                             else 'L' + name.replace('.', '/') + ';')
    sections = {name: document.get(name) for name in (
        'fragmentDualPane', 'fragmentLyricsRuntime', 'fragmentKaraokeWidth', 'fragmentTabletVideoHandoff')}
    if 'autoMix' in document:
        if document['autoMix'] == 1 and document['versionCode'] >= 1614 and document['productionEnabled']:
            contract = json.loads((PROFILE_DIRECTORY / 'auto-mix-v1.json').read_text(encoding='utf-8'))
            fetch = contract.pop('analysisFetch')
            variant = fetch['builds'].get(str(document['versionCode']))
            if variant in fetch:
                for group, roles in fetch[variant].items():
                    contract[group].update(roles)
                progress = contract['progressUi']
                for role in ('seekBarClass', 'qualityTextClass', 'coverImageClass'):
                    if descriptor(progress[role]) not in classes:
                        failures.append(f'autoMix.progressUi.{role}: missing {progress[role]} class')
                for role, source in progress['paneMethods'].items():
                    member = (document.get('fragmentDualPane') or {}).get('methods', {}).get(source)
                    if member:
                        contract['methods'][role] = member
                    else:
                        failures.append(f'autoMix.progressUi.{role}: missing {source} descriptor')
                sections['autoMix'] = contract
            else:
                failures.append('autoMix: missing analysis fetch variant for exact host')
        else:
            failures.append('autoMix: unsupported contract or host')
    sections['fragmentChrome.members'] = (document.get('fragmentChrome') or {}).get('members')
    lyrics_component = document.get('lyricsComponent')
    if lyrics_component is not None:
        if not isinstance(lyrics_component, dict) or lyrics_component.get('contractVersion') != 4:
            failures.append('lyricsComponent: missing versioned contract')
        else:
            required = {
                'methods': {'mediaBrowser', 'mediaPosition', 'isPlaying', 'playWhenReady', 'seek', 'play',
                            'playerEvents', 'hasPlayerEvent', 'addChromeScrollListener',
                            'removeChromeScrollListener', 'chromeScrollState', 'chromeScrolled'},
                'fields': {'listenerFragment', 'playerEventFlags', 'chromeScrollListeners',
                           'nativeAdapter', 'translationSelected', 'pronunciationSelected'},
            }
            for group, roles in required.items():
                entries = lyrics_component.get(group)
                for role in sorted(roles - (entries.keys() if isinstance(entries, dict) else set())):
                    failures.append(f'lyricsComponent.{group}.{role}: missing required role')
            sections['lyricsComponent'] = lyrics_component
    local_clock = document.get('lyricsComponentLocalClock')
    if local_clock is not None:
        if not isinstance(local_clock, dict) or local_clock.get('contractVersion') != 1:
            failures.append('lyricsComponentLocalClock: missing versioned contract')
        else:
            for group, roles in {'methods': {'routeExtras', 'positionUs'}, 'fields': {'positionSupplier'}}.items():
                entries = local_clock.get(group)
                for role in sorted(roles - (entries.keys() if isinstance(entries, dict) else set())):
                    failures.append(f'lyricsComponentLocalClock.{group}.{role}: missing required role')
            sections['lyricsComponentLocalClock'] = local_clock
    direct_entry = document.get('lyricsDirectEntry')
    if direct_entry is not None:
        if not isinstance(direct_entry, dict):
            failures.append('lyricsDirectEntry: invalid member inventory')
        else:
            click_class = direct_entry.get('songLyricsClickClass')
            if not isinstance(click_class, str) or descriptor(click_class) not in classes:
                failures.append('lyricsDirectEntry.songLyricsClickClass: class not found')
            required = {
                'methods': {'paneAvailable', 'activity', 'bindControls', 'notifyPlaybackItem'},
                'fields': {'controlItem', 'controlLyricsButton', 'controlLyricsClick'},
            }
            for group, roles in required.items():
                entries = direct_entry.get(group)
                for role in sorted(roles - (entries.keys() if isinstance(entries, dict) else set())):
                    failures.append(f'lyricsDirectEntry.{group}.{role}: missing required role')
            if 'songLyricsClickActionId' in direct_entry:
                action = direct_entry.get('fields', {}).get('songLyricsClickAction', {})
                if (type(direct_entry['songLyricsClickActionId']) is not int or
                        action.get('type') != 'int' or action.get('owner') != click_class):
                    failures.append('lyricsDirectEntry.songLyricsClickAction: missing exact action field')
            sections['lyricsDirectEntry'] = direct_entry
    component_presentation = document.get('lyricsComponentPresentation')
    if component_presentation is not None:
        if not isinstance(component_presentation, dict) or component_presentation.get('contractVersion') not in (1, 2):
            failures.append('lyricsComponentPresentation: missing versioned contract')
        else:
            required = {
                'methods': {'liveValue', 'setLiveValue', 'translationAvailable', 'pronunciationAvailable',
                            'translationPreference', 'pronunciationPreference', 'setTranslationPreference',
                            'setPronunciationPreference', 'setEmpty', 'finishLoading', 'showLoading'},
                'fields': {'viewModel', 'emptyLabel', 'loadingFragment'},
            }
            for group, roles in required.items():
                entries = component_presentation.get(group)
                for role in sorted(roles - (entries.keys() if isinstance(entries, dict) else set())):
                    failures.append(f'lyricsComponentPresentation.{group}.{role}: missing required role')
            sections['lyricsComponentPresentation'] = component_presentation
            if component_presentation['contractVersion'] == 2:
                section = 'lyricsComponentPresentation.pronunciationLayout'
                layout = component_presentation.get('pronunciationLayout')
                sections[section] = layout
                try:
                    getter = layout['methods']['getOption']
                    observer = layout['methods']['optionChanged']
                    fragment = layout['fields']['observerFragment']
                    enum_type = descriptor(getter['returns'])
                    if (getter['parameters'] != [] or getter['static'] is not True or
                            observer['parameters'] != [getter['returns']] or observer['name'] != 'onChanged' or
                            observer['returns'] != 'void' or observer['static'] is not False or
                            observer['owner'] != fragment['owner'] or fragment.get('static', False) or
                            fragment['type'] != component_presentation['fields']['viewModel']['owner']):
                        failures.append(f'{section}: invalid getter/observer relationship')
                    native_enum = classes.get(enum_type, {})
                    constants = {name for name, flags in native_enum.get('field_access', {}).items()
                                 if flags & 0x4008 == 0x4008 and native_enum['fields'][name] == enum_type}
                    if (native_enum.get('super') != 'Ljava/lang/Enum;' or 'LYRICS' not in constants or
                            not constants.intersection({'TRANSLITERATION', 'PRONUNCIATION'})):
                        failures.append(f'{section}: {enum_type} lacks the native layout enum constants')
                except (KeyError, AttributeError, TypeError) as error:
                    failures.append(f'{section}: incomplete layout contract ({error})')
    pronunciation = document.get('lyricPronunciation')
    if pronunciation is None and lyrics_component is not None:
        failures.append('lyricPronunciation.methods.requestLyrics: missing official pronunciation request')
    elif pronunciation is not None:
        sections['lyricPronunciation'] = pronunciation
        required_methods = {'requestLyrics'} if not uses_legacy_lyrics(document) else {
            'evaluate', 'match', 'songInfo', 'address', 'songLanguage', 'setTranslation',
            'pronunciationLanguages', 'vectorSize', 'vectorGet',
        }
        methods = pronunciation.get('methods') if isinstance(pronunciation, dict) else None
        for role in sorted(required_methods - (methods.keys() if isinstance(methods, dict) else set())):
            failures.append(f'lyricPronunciation.methods.{role}: missing required role')
    lyrics_menu = document.get('lyricsMenu')
    if lyrics_menu is not None:
        sections['lyricsMenu'] = lyrics_menu
        for group, roles in {
            'methods': {'evaluate', 'chromeVisibility', 'resume', 'getActivity'},
            'fields': {'listenerFragment', 'fragmentBinding', 'fragmentPopup', 'menuAnchor'},
            'constructors': {'menuReadyCallback'},
        }.items():
            entries = lyrics_menu.get(group) if isinstance(lyrics_menu, dict) else None
            for role in sorted(roles - (entries.keys() if isinstance(entries, dict) else set())):
                failures.append(f'lyricsMenu.{group}.{role}: missing required role')
    settings = document.get('settings') or {}
    presentation = document.get('metadataPresentation')
    if presentation is not None:
        required = {'methods': {'createState', 'readState', 'writeState', 'entityType', 'lockup', 'roomPrepare', 'pagedRow', 'pagedRebuild'},
                    'fields': {'searchSongRow', 'searchGridRow'}}
        if not isinstance(presentation, dict) or presentation.get('contractVersion') != 1:
            failures.append('metadataPresentation: missing versioned contract')
        else:
            for group, roles in required.items():
                entries = presentation.get(group, {})
                if not isinstance(entries, dict):
                    failures.append(f'metadataPresentation.{group}: invalid inventory')
                    continue
                for role in sorted(roles - entries.keys()):
                    failures.append(f'metadataPresentation.{group}.{role}: missing required role')
            sections['metadataPresentation'] = presentation
    settings_members = settings.get('members')
    if settings_members is not None:
        if not isinstance(settings_members, dict) or settings_members.get('contractVersion') != 1:
            failures.append('settings.members: missing versioned contract')
        else:
            methods = settings_members.get('methods', {})
            for role, owner_key, name_key, returns in (
                    ('preferenceItems', 'viewModelClass', 'preferenceItemsMethod', 'java.util.List'),
                    ('compose', 'fragmentClass', 'composeMethod', 'void')):
                contract = methods.get(role, {})
                if (contract.get('owner') != settings.get(owner_key) or
                        contract.get('name') != settings.get(name_key) or
                        contract.get('returns') != returns or contract.get('static') is not False):
                    failures.append(f'settings.members.methods.{role}: invalid required role')
            sections['settings.members'] = settings_members
    # Optional independent renderer correction. Missing roles cannot silently pass as an empty inventory.
    wrap = document.get('lyricWrapSweep')
    if wrap is not None:
        if not isinstance(wrap, dict) or wrap.get('contractVersion') != 1:
            failures.append('lyricWrapSweep: missing versioned contract')
        else:
            required = {
                'methods': {'build', 'update', 'rushUpdate', 'fadeUpdate', 'staticMask', 'rebind', 'bind', 'recycle', 'document',
                            'clearMasks', 'textView', 'maskUpdate', 'animationTag', 'mediaBrowser',
                            'mediaPosition', 'seek', 'pause', 'pauseRequested', 'resume'},
                'fields': {'topMasks', 'bottomMasks', 'maskFirst', 'maskLast', 'wordBegin', 'wordDuration',
                           'bindingRoot', 'holderBinding', 'adapterCallback', 'callbackFragment', 'featherPixels',
                           'listenerMask', 'listenerColors', 'listenerFeather', 'listenerRtl', 'wordText', 'wordAnimator',
                           'words', 'backgroundWords', 'pronunciationWords', 'pronunciationBackgroundWords',
                           'foregroundInactiveColors', 'backgroundInactiveColors', 'fadeMask'},
            }
            for group, roles in required.items():
                for role in sorted(roles - wrap.get(group, {}).keys()):
                    failures.append(f'lyricWrapSweep.{group}.{role}: missing required role')
            sections['lyricWrapSweep'] = wrap
    # Independent native active-row retention; an absent section leaves the capability unsupported.
    background = document.get('lyricBackgroundHighlight')
    if background is not None:
        if not isinstance(background, dict) or background.get('contractVersion') != 4:
            failures.append('lyricBackgroundHighlight: missing versioned contract')
        else:
            required = {
                'methods': {'commit', 'lineSubset', 'notifyRow', 'mapPosition', 'focus', 'payloadKind', 'document', 'detach',
                            'lineCount', 'lineAt', 'lineGet', 'lineId', 'backgroundWords',
                            'pronunciationBackgroundWords', 'vectorSize', 'vectorGet', 'wordGet',
                            'timingBegin', 'timingEnd', 'mediaBrowser', 'mediaPosition', 'seek',
                            'pause', 'pauseRequested', 'resume', 'destroyView'},
                'fields': {'reader', 'currentLines', 'previousLines', 'wordHighlightIds', 'backgroundHighlightIds',
                           'adapterCallback', 'callbackFragment', 'focusStart', 'focusEnd'},
            }
            for group, roles in required.items():
                entries = background.get(group, {})
                if not isinstance(entries, dict):
                    failures.append(f'lyricBackgroundHighlight.{group}: invalid inventory')
                    continue
                for role in sorted(roles - entries.keys()):
                    failures.append(f'lyricBackgroundHighlight.{group}.{role}: missing required role')
            sections['lyricBackgroundHighlight'] = background
            entry = background.get('duetEntry')
            if entry is not None:
                key = 'lyricBackgroundHighlight.duetEntry'
                if not isinstance(entry, dict) or entry.get('contractVersion') != 1:
                    failures.append(f'{key}: missing versioned contract')
                else:
                    required = {
                        'methods': {'lineEvent', 'lineAgent'},
                        'fields': {'eventFragment', 'fragmentAdapter'},
                        'constructors': {'request'},
                    }
                    for group, roles in required.items():
                        entries = entry.get(group, {})
                        if not isinstance(entries, dict):
                            failures.append(f'{key}.{group}: invalid inventory')
                            continue
                        for role in sorted(roles - entries.keys()):
                            failures.append(f'{key}.{group}.{role}: missing required role')
                    sections[key] = entry
    # Optional navigation startup prewarm. A declared capability needs its exact contract.
    prewarm = document.get('startupPagePrewarm')
    capability = (document.get('capabilities') or {}).get('startupPagePrewarm') is True
    if prewarm is None and capability:
        failures.append('startupPagePrewarm: capability declared without a contract section')
    if prewarm is not None:
        if not isinstance(prewarm, dict) or prewarm.get('schemaVersion') != 1:
            failures.append('startupPagePrewarm: missing versioned contract')
        elif not isinstance(prewarm.get('members'), dict):
            failures.append('startupPagePrewarm.members: missing complete member inventory')
        else:
            members = prewarm['members']
            required = {
                'methods': {'viewCreated', 'destroyView', 'activity', 'view', 'childManager', 'resumed',
                            'viewModel', 'tabs', 'value', 'selectedTab', 'kindLabel', 'kindId', 'menu', 'selectedId',
                            'find', 'stateSaved', 'arguments', 'add', 'hide', 'onCommit', 'commit', 'tag', 'hidden',
                            'observePlayContext', 'containerView', 'parent', 'libraryViewCreated', 'notifyEvent'},
                'fields': {'modelKind', 'primary', 'reordering'},
                'constructors': {'container', 'transaction'},
            }
            if prewarm.get('tabletNavigationResource'):
                required['methods'].add('tabletMenu')
            observer = members.get('methods', {}).get('observePlayContext', {})
            if observer.get('returns') == 'java.lang.Object':
                required['fields'].update({'playContextOwner', 'playContextStarted',
                                           'playContextOneShot', 'playContextUnit'})
            valid_groups = True
            for group, roles in required.items():
                entries = members.get(group, {})
                if not isinstance(entries, dict):
                    failures.append(f'startupPagePrewarm.members.{group}: invalid inventory')
                    valid_groups = False
                    continue
                for role in sorted(roles - entries.keys()):
                    failures.append(f'startupPagePrewarm.members.{group}.{role}: missing required role')
            if valid_groups:
                sections['startupPagePrewarm.members'] = members
    main = sections.get('fragmentDualPane') or {}
    policy = main.get('songLayoutPolicy')
    if policy == '1606-column':
        sections['fragmentDualPane.songLayout'] = main.get('songLayout')
    elif policy != 'native' or 'songLayout' in main:
        failures.append('fragmentDualPane.songLayoutPolicy: select an explicit, consistent layout policy')
    for role in ('artwork', 'metadata', 'controls', 'progress', 'binding', 'restoration'):
        if not str(main.get('layoutReview', {}).get(role, '')).strip():
            failures.append(f'fragmentDualPane.layoutReview.{role}: missing comparison evidence')
    checks = 0
    method_only_sections = {'lyricPronunciation', 'settings.members'}
    for section, data in sections.items():
        if (not isinstance(data, dict) or not data.get('methods') or
                (section not in method_only_sections and not data.get('fields'))):
            failures.append(f'{section}: missing complete member inventory')
            continue
        for group in ('methods', 'fields', 'constructors'):
            for role, contract in data.get(group, {}).items():
                checks += 1
                try:
                    if section == 'fragmentChrome.members' and group == 'methods' and role == 'activityTouch':
                        # This public framework method is absent from the application's DEX.
                        if contract != dict(owner='android.app.Activity', name='dispatchTouchEvent',
                                            parameters=['android.view.MotionEvent'], returns='boolean', static=False):
                            failures.append(f'{section}.{group}.{role}: invalid framework descriptor')
                        continue
                    native = classes.get(descriptor(contract['owner']), {})
                    if group == 'fields':
                        flags = native.get('field_access', {}).get(contract['name'])
                        valid = (native.get('fields', {}).get(contract['name']) == descriptor(contract['type'])
                                 and flags is not None and bool(flags & 8) == contract.get('static', False))
                    else:
                        name = '<init>' if group == 'constructors' else contract['name']
                        returns = 'V' if group == 'constructors' else descriptor(contract['returns'])
                        signature = name + '(' + ''.join(map(descriptor, contract['parameters'])) + ')' + returns
                        flags = native.get('method_access', {}).get(signature)
                        # The runtime resolves constructors by parameter types, including R8 callbacks.
                        forbidden = 0 if group == 'constructors' else (
                            0x40 | 0x1000 | (0 if contract.get('invocationOnly') else 0x400)
                        )
                        valid = (flags is not None and not flags & forbidden
                                 and bool(flags & 8) == contract.get('static', False))
                    if not valid:
                        failures.append(f'{section}.{group}.{role}: invalid exact descriptor {contract}')
                except (KeyError, TypeError, AttributeError) as error:
                    failures.append(f'{section}.{group}.{role}: incomplete descriptor ({error})')
    return checks


def verify_artist_compose_contract(document, classes, failures):
    """Optional artist surface; a partial declaration cannot suppress required invocation checks."""
    surface = document.get('hookTargets', {}).get('ARTIST_SURFACE_CLASSES', [])
    declared = [target.get('runtimeMemberNames', {}).get('ARTIST_RUNTIME_ROLE') for target in surface]
    roles = {'compose_profile_view_model', 'compose_profile_success_state'}
    if 'artistComposeProfile' not in document and not roles.intersection(declared):
        return 0
    for role in sorted(roles):
        if declared.count(role) != 1:
            failures.append(f'artistComposeProfile: expected one surface role {role}')
    data = document.get('artistComposeProfile')
    if not isinstance(data, dict) or data.get('contractVersion') != 1:
        failures.append('artistComposeProfile: missing versioned contract')
        return 0
    for key in ('artistType', 'topSongsView'):
        if not isinstance(data.get(key), str) or not data[key].strip():
            failures.append(f'artistComposeProfile.{key}: missing semantic key')
    required = {
        'methods': {'setUiState', 'headerData', 'shelves', 'entityType', 'entityTitle', 'entityViews', 'viewEntities'},
        'fields': {'id', 'title', 'header', 'shelves', 'entity', 'revision'},
        'constructors': {'success'},
    }
    primitive = {'void': 'V', 'long': 'J', 'int': 'I', 'boolean': 'Z'}
    def descriptor(name):
        return primitive.get(name, name.replace('.', '/') if name.startswith('[') else 'L' + name.replace('.', '/') + ';')
    checks = 0
    for group, expected in required.items():
        entries = data.get(group, {})
        if not isinstance(entries, dict):
            failures.append(f'artistComposeProfile.{group}: invalid inventory')
            continue
        for role in sorted(expected - entries.keys()):
            failures.append(f'artistComposeProfile.{group}.{role}: missing required role')
        for role, contract in entries.items():
            checks += 1
            try:
                native = classes.get(descriptor(contract['owner']), {})
                if group == 'fields':
                    valid = (native.get('fields', {}).get(contract['name']) == descriptor(contract['type'])
                             and not native.get('field_access', {}).get(contract['name'], 8) & 8)
                else:
                    name = '<init>' if group == 'constructors' else contract['name']
                    returns = 'V' if group == 'constructors' else descriptor(contract['returns'])
                    signature = name + '(' + ''.join(map(descriptor, contract['parameters'])) + ')' + returns
                    flags = native.get('method_access', {}).get(signature)
                    valid = (flags is not None and not flags & (8 | 0x40 | 0x400 | 0x1000)
                             and (group == 'constructors' or contract['static'] is False))
                if not valid:
                    failures.append(f'artistComposeProfile.{group}.{role}: invalid exact instance descriptor')
            except (KeyError, TypeError, AttributeError) as error:
                failures.append(f'artistComposeProfile.{group}.{role}: incomplete descriptor ({error})')
    try:
        m, f, c = data['methods'], data['fields'], data['constructors']['success']
        surface_classes = {target['runtimeMemberNames']['ARTIST_RUNTIME_ROLE']: target['className'] for target in surface}
        vm, state, entity = (surface_classes[role] for role in
                             ('compose_profile_view_model', 'compose_profile_success_state', 'media_entity'))
        assert all(m[role]['owner'] == vm for role in ('setUiState', 'headerData', 'shelves'))
        assert all(f[role]['owner'] == state for role in required['fields'])
        assert len({f[role]['name'] for role in required['fields']}) == 6
        assert [f[role]['type'] for role in ('id', 'title', 'shelves', 'entity', 'revision')] == [
            'java.lang.String', 'java.lang.String', 'java.util.List', entity, 'long']
        assert c['owner'] == state and c['parameters'] == [f[role]['type'] for role in
                                                        ('id', 'title', 'header', 'shelves', 'entity', 'revision')]
        assert m['setUiState']['returns'] == 'void' and len(m['setUiState']['parameters']) == 1
        ancestor = descriptor(state)
        publisher_type = descriptor(m['setUiState']['parameters'][0])
        while ancestor in classes and ancestor != publisher_type:
            ancestor = classes[ancestor]['super']
        assert ancestor == publisher_type
        for role in ('headerData', 'shelves'):
            assert m[role]['parameters'] == [entity]
            assert m[role]['returns'] == f['header' if role == 'headerData' else 'shelves']['type']
        for role, returns in (('entityType', 'java.lang.String'), ('entityTitle', 'java.lang.String'),
                              ('entityViews', 'java.util.Map')):
            assert m[role]['owner'] == entity and m[role]['parameters'] == [] and m[role]['returns'] == returns
        assert m['viewEntities']['parameters'] == [] and m['viewEntities']['returns'] == '[L' + entity + ';'
    except (KeyError, TypeError, AttributeError, AssertionError) as error:
        failures.append(f'artistComposeProfile: state/entity/builder relationship mismatch ({error})')
    return checks


def uses_legacy_lyrics(document):
    return document.get('family') == 'legacy-activity' or 'lyricsComponent' not in document


def verify_lyric_blur_contract(document, classes, failures):
    """Independent blur inventory for both host families; run only when the verifier is requested."""
    data = document.get('lyricBlur')
    if not uses_legacy_lyrics(document) or not document.get('productionEnabled'):
        return 0
    if not isinstance(data, dict) or data.get('contractVersion') != 1:
        failures.append('lyricBlur: missing versioned production contract')
        return 0
    adapter_roles = ('Commit', 'Snapshot', 'Map', 'Type', 'Id', 'Reader', 'Token', 'Document', 'Bind', 'Payload', 'Recycle')
    native_roles = ('nativeLine', 'nativeWord', 'nativeBackground', 'nativePronunciation', 'nativePronunciationBackground')
    word_roles = ('wordProgress',)
    required_methods = {
        'createView', 'destroyView', 'resume', 'installDocument', 'readerCount', 'readerLine', 'lineGet', 'nativeLineId',
        'lineVectorSize', 'lineVectorGet', 'wordVectorSize', 'wordVectorGet', 'wordGet', 'wordLine', 'nativeWordId',
        'getAdapter', 'getScrollState', 'setScrollState', 'onTouchEvent', 'onInterceptTouchEvent', 'rowPosition',
        'rowHolder', 'registerChildListener', 'childAttach', 'childDetach', 'vmWord', 'vmLine', 'seek', 'seekItem',
        'nativeLineBegin', 'nativeLineEnd', 'mediaBrowser', 'mediaPosition', 'wordAnimationTag',
    } | {prefix + role for prefix in ('line', 'word') for role in adapter_roles} | set(native_roles) | {
        role + phase for role in word_roles for phase in ('Start', 'End')}
    required_fields = {
        'binding', 'recycler', 'activeAdapter', 'viewModel', 'holderView', 'holderId', 'holderType', 'wordLineId',
        'wordAnimator', 'childListeners', 'words', 'backgroundWords', 'pronunciationWords',
        'pronunciationBackgroundWords', 'instrumentalPosition', 'wordInstrumentalPosition',
    } | set(native_roles) | {role + 'Model' for role in word_roles}
    primitive = {'void': 'V', 'int': 'I', 'long': 'J', 'float': 'F', 'boolean': 'Z'}
    def descriptor(name):
        return primitive.get(name, name.replace('.', '/') if name.startswith('[') else 'L' + name.replace('.', '/') + ';')
    checks = 0
    for group, required in (('methods', required_methods), ('fields', required_fields)):
        declared = data.get(group, {})
        for role in sorted(required - declared.keys()):
            failures.append(f'lyricBlur.{group}.{role}: missing required role')
        for role, contract in declared.items():
            checks += 1
            try:
                native = classes.get(descriptor(contract['owner']), {})
                if group == 'fields':
                    valid = (native.get('fields', {}).get(contract['name']) == descriptor(contract['type'])
                             and not native.get('field_access', {}).get(contract['name'], 8) & 8)
                else:
                    signature = contract['name'] + '(' + ''.join(map(descriptor, contract['parameters'])) + ')' + descriptor(contract['returns'])
                    flags = native.get('method_access', {}).get(signature)
                    forbidden = 0x40 | 0x1000 | (0 if contract.get('invocationOnly') else 0x400)
                    valid = flags is not None and not flags & forbidden and bool(flags & 8) == contract['static']
                if not valid:
                    failures.append(f'lyricBlur.{group}.{role}: invalid exact descriptor')
            except (KeyError, TypeError, AttributeError) as error:
                failures.append(f'lyricBlur.{group}.{role}: incomplete descriptor ({error})')
    return checks


def verify_lyric_result_submission(document, classes, failures):
    """Check the explicitly declared result channel, without inferring missing roles."""
    data = document.get('lyricResultSubmission')
    if data is None:
        return 0
    if not isinstance(data, dict) or data.get('contractVersion') != 1:
        failures.append('lyricResultSubmission: invalid versioned contract')
        return 0
    script = data.get('methods', {}).get('pointerScript', {})
    if uses_legacy_lyrics(document) and script.get('returns') != 'boolean':
        failures.append('lyricResultSubmission.pointerScript: setScript returns boolean')
    primitive = {'void': 'V', 'int': 'I', 'long': 'J', 'boolean': 'Z'}
    def descriptor(name):
        return primitive.get(name, name.replace('.', '/') if name.startswith('[')
                             else 'L' + name.replace('.', '/') + ';')
    checks = 0
    required = {
        'methods': {'resultSet', 'resultPost', 'resultValue', 'fragmentResume', 'buildIndex', 'loadLyrics', 'systemLyricsLanguage',
                    'pointerGet', 'pointerAdamId', 'pointerScript', 'clear'},
        'fields': {'fragmentViewModel', 'lyricsResult'},
    }
    if not uses_legacy_lyrics(document):
        required['methods'] -= {'systemLyricsLanguage', 'pointerScript'}
    for group in ('methods', 'fields'):
        entries = data.get(group)
        if not isinstance(entries, dict) or not entries:
            failures.append(f'lyricResultSubmission.{group}: missing inventory')
            continue
        for role in sorted(required[group] - entries.keys()):
            failures.append(f'lyricResultSubmission.{group}.{role}: missing required role')
        for role, member in entries.items():
            checks += 1
            try:
                native = classes.get(descriptor(member['owner']), {})
                if group == 'fields':
                    valid = (native.get('fields', {}).get(member['name']) == descriptor(member['type'])
                             and not native.get('field_access', {}).get(member['name'], 8) & 8)
                else:
                    signature = member['name'] + '(' + ''.join(map(descriptor, member['parameters'])) + ')' + descriptor(member['returns'])
                    flags = native.get('method_access', {}).get(signature)
                    valid = (flags is not None and not flags & (0x40 | 0x400 | 0x1000)
                             and bool(flags & 8) == member.get('static', False))
                if not valid:
                    failures.append(f'lyricResultSubmission.{group}.{role}: invalid exact descriptor')
            except (KeyError, TypeError, AttributeError) as error:
                failures.append(f'lyricResultSubmission.{group}.{role}: incomplete descriptor ({error})')
    return checks


def loose_apks(paths):
    manifest = None
    if len(paths) == 1 and paths[0].is_dir():
        directory = paths[0]
        paths = sorted(directory.iterdir())
        metadata = directory / "manifest.json"
        if metadata in paths:
            paths.remove(metadata)
            manifest = json.loads(metadata.read_bytes())
    if not paths:
        raise SystemExit("No APK files in directory")
    bases, splits = [], []
    for path in paths:
        if not path.is_file() or path.suffix.lower() != ".apk":
            raise SystemExit(f"Expected an existing .apk file: {path}")
        try:
            with zipfile.ZipFile(path) as apk:
                attributes = _manifest_module.manifest_attributes(apk.read("AndroidManifest.xml"))
        except (zipfile.BadZipFile, KeyError, ValueError, ParseError, IndexError, struct.error) as error:
            raise SystemExit(f"Invalid APK or AndroidManifest.xml in {path}: {error}") from error
        if attributes.get("split"):
            splits.append(path)
        else:
            bases.append(path)
    if not bases:
        raise SystemExit("No base APK found in split APKs")
    if len(bases) > 1:
        raise SystemExit("Multiple base APKs: " + ", ".join(map(str, bases)))
    return bases[0].name, manifest, bases + splits


def package_inputs(paths, stack):
    path = paths[0]
    if len(paths) > 1 or path.is_dir():
        return loose_apks(paths)
    package = stack.enter_context(zipfile.ZipFile(path))
    names = package.namelist()
    manifest = json.loads(package.read("manifest.json")) if "manifest.json" in names else None
    members = [name for name in names if name.endswith(".apk")]
    base = next((name for name in members if "config" not in name), None)
    base_name = base or path.name
    source = zipfile.Path(package, base) if base else path
    splits = [zipfile.Path(package, name) for name in members if name != base_name]
    return base_name, manifest, [source, *splits]


def open_apk(source):
    if isinstance(source, zipfile.Path):
        source = io.BytesIO(source.read_bytes())
    return zipfile.ZipFile(source)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("package", nargs="+", type=Path, help="APK, XAPK, APKS, APKM, split directory or APK paths")
    parser.add_argument("--version-name", default=None)
    parser.add_argument("--version-code", default=None)
    parser.add_argument("--profile", type=Path, help="explicit profile, including a disabled research build")
    parser.add_argument("--glass", action="store_true", help="also verify the phone glass seams")
    parser.add_argument("--resource-dump", type=Path, help="check host resource names and types against aapt2 dump resources output")
    args = parser.parse_args()

    with ExitStack() as stack:
        try:
            base_name, manifest, sources = package_inputs(args.package, stack)
            apk = stack.enter_context(open_apk(sources[0]))
            package_name, actual_name, actual_code = _manifest_module.manifest_identity(apk.read('AndroidManifest.xml'))
        except (OSError, zipfile.BadZipFile, KeyError, ValueError, ParseError, IndexError, struct.error) as error:
            raise SystemExit(f"Invalid package or base APK: {error}") from error
        if package_name != 'com.apple.android.music':
            raise SystemExit('Unexpected manifest package: '+package_name)
        version_name = args.version_name or actual_name
        version_code = args.version_code or str(actual_code)
        if (version_name,str(version_code)) != (actual_name,str(actual_code)):
            raise SystemExit(f'Claimed tuple {version_name}/{version_code} differs from binary manifest {actual_name}/{actual_code}')
        if manifest and ((manifest.get('version_name') and manifest['version_name'] != actual_name) or
                         (manifest.get('version_code') and str(manifest['version_code']) != str(actual_code))):
            raise SystemExit('Split package manifest disagrees with base Android manifest')
        profile = PROFILES.get((version_name or "", str(version_code)))
        document = None
        if args.profile:
            document = json.loads(args.profile.read_text(encoding="utf-8"))
            if (document["packageName"], document["versionName"], int(document["versionCode"])) != (
                package_name, actual_name, actual_code
            ):
                raise SystemExit("Explicit profile differs from binary manifest")
            profile = document["verification"]
        if profile is None:
            raise SystemExit(
                "Unsupported or undocumented version tuple: %s (%s). Known profiles: %s"
                % (version_name, version_code, ", ".join("%s (%s)" % key for key in sorted(PROFILES))),
            )
        if version_code != profile["version_code"]:
            raise SystemExit(
                "Version tuple mismatch: %s (%s) does not match the recorded %s profile"
                % (version_name, version_code, profile["version_code"]),
            )

        if document is None:
            candidate = PROFILE_DIRECTORY / f"{actual_name}-{actual_code}.json"
            if candidate.is_file():
                document = json.loads(candidate.read_text(encoding="utf-8"))
        code_owners = set()
        if document:
            controller = collection_roles(document).get('playlist_controller')
            if controller:
                code_owners.add(class_descriptor(controller['className']))
            if 'fragmentChrome' in document:
                opening = document['fragmentChrome']['members']['methods']['drawerOpen']
                code_owners.add(class_descriptor(opening['owner']))

        ALIASED_TYPES = profile.get("aliases", {})
        GLASS_METHODS = profile.get("glass_methods", {})
        LAYOUTS = profile.get("layouts", [])
        classes = {}
        available_layouts = set()

        def scan(part):
            available_layouts.update(part.namelist())
            for name in part.namelist():
                if name.endswith(".dex"):
                    classes.update(dex_classes(part.read(name), code_owners))

        scan(apk)
        for source in sources[1:]:
            with open_apk(source) as split:
                scan(split)

        failures = []
        checks = 0

        if document:
            checks += verify_fragment_contracts(document, classes, failures)
            checks += verify_library_refresh(document, classes, failures)
            checks += verify_playlist_and_drawer_contracts(document, classes, failures)
            checks += verify_artist_compose_contract(document, classes, failures)
            checks += verify_lyric_blur_contract(document, classes, failures)
            checks += verify_lyric_result_submission(document, classes, failures)
            def descriptor(name):
                primitive = {'void':'V','int':'I','long':'J','float':'F','boolean':'Z',
                             'double':'D','byte':'B','short':'S','char':'C'}
                return primitive.get(name, name.replace('.', '/') if name.startswith('[')
                                     else 'L' + name.replace('.', '/') + ';')
            for symbol, contract in document['indexed'].get('methodContracts', {}).items():
                checks += 1
                owner = descriptor(contract['owner'])
                signature = contract['name'] + '(' + ''.join(map(descriptor, contract['parameters'])) + ')' + descriptor(contract['returns'])
                flags = classes.get(owner, {}).get('method_access', {}).get(signature)
                # Invocation-only descriptors may name an abstract interface method;
                # reflection dispatches it to the concrete backend. Hook targets still
                # require a non-abstract, non-bridge implementation.
                forbidden = 0x40 | 0x1000 | (0 if contract.get('invocationOnly', False) else 0x400)
                if flags is None or bool(flags & 8) != contract['static'] or flags & forbidden:
                    failures.append(f'invalid exact method contract {symbol}: {owner} {signature}')
            for symbol, contract in document['indexed'].get('fieldContracts', {}).items():
                checks += 1
                owner = descriptor(contract['owner'])
                native = classes.get(owner, {})
                if native.get('fields', {}).get(contract['name']) != descriptor(contract['type']) or native.get('field_access', {}).get(contract['name'], 8) & 8:
                    failures.append(f'invalid exact field contract {symbol}: {owner} {contract["name"]}')

        for owner, signatures in profile["methods"].items():
            if owner not in classes:
                failures.append("missing class %s" % owner)
                continue
            for signature in signatures:
                checks += 1
                where = find_method(classes, owner, signature)
                if where is None:
                    failures.append("missing method %s %s" % (owner, signature))
        for owner, field_names in profile["fields"].items():
            for field_name in field_names:
                checks += 1
                if owner not in classes:
                    failures.append("missing class %s" % owner)
                elif field_name not in classes[owner]["fields"]:
                    failures.append("missing field %s %s" % (owner, field_name))

        for owner, fields in profile.get("fieldTypes", {}).items():
            for name, expected in fields.items():
                checks += 1
                native = classes.get(owner, {})
                if native.get("fields", {}).get(name) != expected or native.get("field_access", {}).get(name, 8) & 8:
                    failures.append("invalid native field descriptor %s %s:%s" % (owner, name, expected))

        for owner, signatures in ALIASED_TYPES.items():
            for signature in signatures:
                checks += 1
                if owner not in classes:
                    failures.append("missing obfuscated type %s" % owner)
                elif signature not in classes[owner]["methods"]:
                    failures.append("missing alias member %s %s" % (owner, signature))

        query = profile.get("catalog_query")
        if query:
            owner = query["owner"]
            checks += 1
            if owner not in classes:
                failures.append("missing catalog query class %s" % owner)
            elif query["verified"] + CATALOG_QUERY_SHAPE not in classes[owner]["methods"]:
                failures.append(
                    "missing catalog query %s %s"
                    % (owner, query["verified"] + CATALOG_QUERY_SHAPE)
                )
            if query["preferred"] != query["verified"]:
                checks += 1
                if owner in classes and (
                    query["preferred"] + CATALOG_QUERY_SHAPE in classes[owner]["methods"]
                ):
                    failures.append(
                        "%s %s satisfies the catalog query shape on %s, so the verified rename %s "
                        "is unreachable" % (
                            owner,
                            query["preferred"],
                            version_name,
                            query["verified"],
                        )
                    )

        interceptor = profile.get("content_http_interceptor")
        if interceptor:
            owner = interceptor["owner"]
            checks += 1
            if owner not in classes:
                failures.append("missing content HTTP interceptor %s" % owner)
            elif interceptor["signature"] not in classes[owner]["methods"]:
                failures.append(
                    "missing content HTTP interceptor method %s %s"
                    % (owner, interceptor["signature"])
                )
            vacated = interceptor.get("vacated")
            if vacated:
                checks += 1
                vacated_owner, vacated_signature = vacated
                if vacated_owner in classes and (
                    vacated_signature in classes[vacated_owner]["methods"]
                ):
                    failures.append(
                        "%s still declares %s on %s, so the pinned interceptor %s is shadowed"
                        % (vacated_owner, vacated_signature, version_name, owner)
                    )

        if args.resource_dump and document:
            checks += verify_resource_dump(document, args.resource_dump.read_text(encoding='utf-8'), failures)
        if args.glass:
            for owner, signatures in GLASS_METHODS.items():
                for signature in signatures:
                    checks += 1
                    if find_method(classes, owner, signature) is None:
                        failures.append("missing glass hook %s %s" % (owner, signature))
            for layout in LAYOUTS:
                checks += 1
                if layout not in available_layouts:
                    failures.append("missing layout %s" % layout)

        print("package: %s" % ", ".join(map(str, args.package)))
        print("base apk: %s" % base_name)
        print("version tuple: %s (%s)" % (version_name, version_code))
        print("checks: %d, failures: %d" % (checks, len(failures)))
        if failures:
            for failure in failures:
                print("FAIL %s" % failure)
            sys.exit(1)
        print("PASS: Apple Music %s (%s) profile symbols verified" % (version_name, version_code))


if __name__ == "__main__":
    main()
