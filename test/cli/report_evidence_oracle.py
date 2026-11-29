"""Independently inspect a closed HTML fixture and the packaged CLI's session/batch reports.

Run this qualification tool with a built thin bundle, its JDK and the Python packages
markdown-it-py and jsonschema. It opens a disposable catalog copy, never opens the
application/store or a network connection, and requires the original and updated fixture bytes.
Authors: Стефан Колесников and GPT-6.1 Sol.
"""
import argparse
from collections import Counter
import copy
from datetime import datetime
import hashlib
from html.parser import HTMLParser
from importlib.metadata import version
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import tempfile
import time
from urllib.parse import unquote, urldefrag, urljoin, urlsplit

from jsonschema import Draft202012Validator, FormatChecker, ValidationError
from markdown_it import MarkdownIt


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def read_json(text):
    def unique(items):
        result = {}
        for key, value in items:
            require(key not in result, 'Duplicate JSON member ' + key)
            result[key] = value
        return result
    return json.loads(text, object_pairs_hook=unique)


def schema_formats():
    # jsonschema's optional RFC validators are not installed on every release host.
    checks = FormatChecker()

    @checks.checks('date-time', raises=ValueError)
    def timestamp(text):
        if not isinstance(text, str):
            return True
        if not re.fullmatch(r'\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?(?:Z|[+-]\d\d:\d\d)', text):
            return False
        return datetime.fromisoformat(text).tzinfo is not None

    @checks.checks('uri', raises=ValueError)
    def source_uri(text):
        if not isinstance(text, str):
            return True
        parsed = urlsplit(text)
        return (parsed.scheme in ('http', 'https') and bool(parsed.hostname) and parsed.username is None
                and parsed.password is None and not any(ch.isspace() for ch in text))

    return checks


def read_archive(archive, lib, java):
    archive = archive.resolve()
    jars = []
    for dependency in ('h2', 'jsoup', 'jackson-annotations', 'jackson-core', 'jackson-databind'):
        jar, = lib.glob(dependency + '-*.jar')
        jars.append(str(jar.resolve()))
    catalog = archive / 'catalog.mv.db'
    require(catalog.is_file() and not catalog.is_symlink(), 'Expected a closed fixture catalog')
    before = sha(catalog.read_bytes())
    with tempfile.TemporaryDirectory(prefix='onionall-report-oracle-') as directory:
        db_copy = Path(directory) / 'catalog.mv.db'
        shutil.copyfile(catalog, db_copy)
        require(sha(db_copy.read_bytes()) == before, 'Catalog changed while copying')
        command = [str(java), '-Dfile.encoding=UTF-8', '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8',
                   '--class-path', os.pathsep.join(jars), str(HERE / 'report_evidence_oracle_store.java'),
                   str(db_copy.with_suffix('').with_suffix('')), str(archive / 'objects')]
        output = subprocess.run(command, cwd=directory, capture_output=True, timeout=45, check=True)
    require(sha(catalog.read_bytes()) == before, 'Original fixture catalog changed during review')
    data = read_json(output.stdout)
    snapshots = {s['snapshot_id']: s for s in data['snapshots']}
    edges = {(e['snapshot_id'], e['ordinal']): e for e in data['edges']}
    require(len(snapshots) == len(data['snapshots']) and len(edges) == len(data['edges']),
            'Duplicate snapshot or edge identity in qualification fixture')
    return snapshots, edges, data['files'], before


class HtmlWitness(HTMLParser):
    """Passive parser of actual source anchors and literal text; never resolves a resource."""

    def __init__(self, html):
        super().__init__(convert_charrefs=True)
        self.hrefs = []
        self.parts = []
        self.feed(html)
        self.close()

    def handle_starttag(self, tag, attrs):
        href = dict(attrs).get('href')
        if tag in ('a', 'area') and isinstance(href, str):
            self.hrefs.append(href)

    def handle_data(self, data):
        self.parts.append(data)


def markdown(path, body, export, approved_urls):
    parser = MarkdownIt('commonmark', {'html': True}).enable('table')
    tokens = parser.parse(body)
    pending = list(tokens)
    fences = []
    while pending:
        token = pending.pop()
        pending.extend(token.children or [])
        require(token.type not in ('html_block', 'html_inline', 'image'),
                f'Active markup in {path.name}: {token.type}')
        if token.type == 'fence':
            fences.append(token.content)
        if token.type == 'link_open':
            href = token.attrGet('href')
            target = urlsplit(href)
            if target.scheme or target.netloc:
                require(href in approved_urls, 'Unapproved Markdown link')
            else:
                relative = unquote(target.path)
                require(not relative.startswith(('/', '\\')) and '\\' not in relative,
                        'Unexpected absolute Markdown path')
                if relative:
                    file = (path.parent / relative).resolve()
                    require(file.is_relative_to(export.resolve()) and file.is_file(),
                            'Missing or out-of-report Markdown link')
    html = parser.renderer.render(tokens, parser.options, {})
    return ''.join(HtmlWitness(html).parts), fences


def assert_route(route, row, snapshots, edges, archive):
    require(route['job_id'] == row['approved_source_id'], 'Route job does not match the source')
    require(route.get('traversal_verified') is False, 'Stored edges cannot attest traversal')
    path = route['path']
    page_ids = route['page_ids']
    if not page_ids:
        require(not path and route['status'] != 'FOUND', 'Route claims a missing path')
        return
    require(route['hop_count'] == len(path) == len(page_ids) - 1, 'Incorrect route length')
    require(route['from_page_id'] == page_ids[0] and route['to_page_id'] == page_ids[-1] == row['page_id'],
            'Route endpoints disagree with the finding')
    page_evidence = route['page_evidence']
    require([p['page_id'] for p in page_evidence] == page_ids, 'Route page ordering changed')
    require(page_evidence[-1]['snapshot_id'] == row['snapshot_id'], 'Route ends at a different snapshot')
    for page in page_evidence:
        stored = snapshots[page['snapshot_id']]
        for key in ('page_id', 'canonical_url', 'content_hash', 'source_kind', 'fetched_at', 'http_status'):
            require(page[key] == stored[key], 'Route page disagrees with catalog: ' + key)
    for i, edge in enumerate(path):
        key = (edge['snapshot_id'], edge['ordinal'])
        require(key in edges, 'Claimed edge absent from H2')
        stored = edges[key]
        require(all(edge.get(field) == value for field, value in stored.items()), 'Route edge column mismatch')
        require([edge['source_page_id'], edge['target_page_id']] == page_ids[i:i + 2],
                'Route is not a continuous observed chain')
        source = snapshots[edge['snapshot_id']]
        blob = archive / 'objects' / (source['content_hash'] + '.html')
        witness = HtmlWitness(blob.read_text(encoding='utf-8'))
        hrefs = {urldefrag(urljoin(edge['source_url'], href)).url for href in witness.hrefs}
        require(edge['target_url'] in hrefs, 'Observed fixture link absent from source snapshot bytes')
        if edge['snapshot_id'] != page_evidence[i]['snapshot_id']:
            require(route.get('provenance') == 'MIXED_OR_HISTORICAL', 'An older edge was presented as current')


def assert_finding(row, schema, snapshots, edges, archive):
    schema.validate(row)
    incomplete = row['kind'] == 'PARTIAL' and row['locator'] is None
    if incomplete:
        require(not row['text'] and bool(row['limitations']), 'A partial finding needs a reason and cannot claim an unlocated excerpt')
    if row['snapshot_id'] is None:
        require(incomplete, 'Source evidence lacks a snapshot identity')
        return
    stored = snapshots.get(row['snapshot_id'])
    require(stored is not None, 'Unknown snapshot')
    fields = {'approved_source_id': 'job_id', 'page_id': 'page_id', 'content_hash': 'content_hash',
              'observed_url': 'canonical_url', 'source_kind': 'source_kind',
              'fetched_at': 'fetched_at', 'recorded_at': 'recorded_at'}
    for label, db_field in fields.items():
        if not incomplete or row[label] is not None:
            require(row[label] == stored[db_field], 'Evidence disagrees with catalog: ' + label)
    require(stored['approved'], 'Source labelled approved has an unapproved crawl plan')
    html = stored['document_format'] == 'HTML'
    raw = (archive / 'objects' / (stored['content_hash'] + ('.html' if html else '.txt'))).read_bytes()
    require(sha(raw) == stored['content_hash'], 'Immutable object digest mismatch')
    if row['route'] is not None:
        assert_route(row['route'], row, snapshots, edges, archive)
    if incomplete:
        return
    locator = row['locator']
    require(locator['basis'] == ('JSOUP_DOCUMENT_TEXT_UTF16' if html else 'SOURCE_TEXT_UTF16'),
            'Locator basis disagrees with the stored document format')
    units = stored['extracted_text'].encode('utf-16-le')
    start, end = locator['start_utf16'], locator['end_utf16']
    require(0 <= start < end <= len(units) // 2, 'Bad UTF-16 range')
    excerpt = units[2 * start:2 * end].decode('utf-16-le')
    require(excerpt == row['text'], 'Locator text differs from the snapshot projection')


def negative_controls(sample, schema, snapshots, edges, archive, revised_hash):
    rejected = []

    def reject(name, action):
        try:
            action()
        except (ValueError, ValidationError):
            rejected.append(name)
        else:
            raise ValueError('Negative control accepted: ' + name)

    for name, patch in [
        ('substituted digest', {'content_hash': revised_hash}),
        ('shifted UTF-16 locator', {'locator': dict(sample['locator'], start_utf16=sample['locator']['start_utf16'] + 1)}),
        ('source-text locator used on HTML', {'locator': dict(sample['locator'], basis='SOURCE_TEXT_UTF16')}),
        ('wrong version of same page', {'snapshot_id': snapshots[sample['snapshot_id']]['latest_snapshot']}),
        ('unknown finding kind', {'kind': 'UNCLASSIFIED'}),
    ]:
        reject(name, lambda: assert_finding(sample | patch, schema, snapshots, edges, archive))
    invented_edge = copy.deepcopy(sample)
    invented_edge['route']['path'][0]['ordinal'] += 1000
    reject('invented edge ordinal', lambda: assert_finding(invented_edge, schema, snapshots, edges, archive))
    for name, text in [('raw HTML node', '<em>inert control</em>'), ('image node', '![control](asset.png)'),
                       ('unapproved link', '[control](https://fixture.invalid)')]:
        reject(name, lambda: markdown(Path('control.md'), text, Path.cwd(), set()))
    return rejected


def source_counter(demo, expect):
    journal = demo / 'archive-requests.jsonl'
    events = [read_json(line) for line in journal.read_bytes().splitlines()]
    require(events and all(e.get('phase') == 'http' and e.get('status') == 200
                           and e.get('method') == 'GET' for e in events), 'Unexpected fixture event')
    counts = dict(Counter(e['path'] for e in events))
    require(counts == {'/index': 2, '/article': 2, '/reply': 1, '/notes.txt': 1}, 'Unexpected fixture request path/count')
    require(counts == expect['requests_before'] == expect['requests_after'], 'Readback changed request counts')
    require(counts.get('/never', 0) == 0, 'Fixture subresource was requested')
    return {'scope': 'OWNED_FIXTURE_HTTP_LOG', 'before': expect['requests_before'],
            'after': expect['requests_after'], 'journal_observations': counts, 'journal_sha256': sha(journal.read_bytes())}


def check_bundle(export, owner_dir, rows):
    """Validate each envelope, hash the exact declared files and reconcile related rows."""
    manifest = read_json((export / 'batch-manifest.json').read_bytes())
    context = {k: manifest[k] for k in ('session_id', 'batch_id')}
    owner = context['session_id'] or context['batch_id']
    require(owner_dir == export / 'sessions' / owner, 'Manifest and owner directory disagree')
    require(all(r['session_id'] == context['session_id'] and r['batch_id'] == context['batch_id'] for r in rows),
            'Finding from a different session or batch')
    required = {'batch-summary.md', 'research-index.md', 'metrics.json', 'events.jsonl'}
    required.update(f'sessions/{owner}/{name}' for name in
                    ('research.md', 'result.json', 'sources.json', 'evidence.jsonl', 'files-manifest.json'))
    actual_files = {p.relative_to(export).as_posix() for p in export.rglob('*') if p.is_file()}
    require(actual_files == required | {'batch-manifest.json'}, 'Unexpected or missing bundle artifact')
    actual_hashes = {name: sha((export / name).read_bytes()) for name in required}
    require(manifest['artifacts'] == actual_hashes, 'Published manifest digests differ from disk')

    def validate(data, fields):
        props = {**{k: {'const': v} for k, v in context.items()}, 'schema_version': {'const': 1}, **fields}
        shape = {'type': 'object', 'properties': props, 'required': list(props)}
        Draft202012Validator(shape, format_checker=schema_formats()).validate(data)
        return data

    number = {'type': 'integer', 'minimum': 0}
    objects = {'type': 'array', 'items': {'type': 'object'}}
    strings = {'type': 'array', 'items': {'type': 'string'}}
    result_status = {'enum': ['PARTIAL', 'ARCHIVED_EVIDENCE']}
    validate(manifest, {'scope': {'enum': ['ARCHIVE_SESSION', 'OFFLINE_ARCHIVE_BATCH']}, 'status': result_status,
                        'artifacts': {'type': 'object', 'additionalProperties': {'type': 'string', 'pattern': '^[0-9a-f]{64}$'}}})
    result = validate(read_json((owner_dir / 'result.json').read_bytes()),
                      {'objective': {'type': 'string'}, 'observed_state': {'type': 'string'}, 'status': result_status,
                       'acquisition_verified': {'const': False}, 'findings': strings, 'conflicts': objects})
    ids = [r['finding_id'] for r in rows]
    by_id = {r['finding_id']: r for r in rows}
    require(len(by_id) == len(ids) and result['findings'] == ids, 'Missing/reordered/duplicate finding identity')
    require(manifest['status'] == result['status'], 'Manifest and result status disagree')
    for conflict in result['conflicts']:
        require(conflict.get('kind') == 'POSSIBLE_CONFLICT' and conflict.get('truth_determined') is False,
                'Inferred disagreement was presented as an observed truth')
        pair = conflict['findings']
        require(len(pair) == len(set(pair)) == 2 and all(k in by_id and by_id[k]['locator'] for k in pair),
                'Conflict must reference two distinct located findings')
    sources = validate(read_json((owner_dir / 'sources.json').read_bytes()), {'sources': objects})['sources']
    keys = ('approved_source_id', 'page_id', 'snapshot_id', 'observed_url', 'content_hash', 'source_kind', 'recorded_at', 'fetched_at')
    expected = []
    for row in rows:
        current = {k: row[k] for k in keys}
        if current not in expected:
            expected.append(current)
        if row['duplicate_of']:
            original = by_id[row['duplicate_of']]
            require(original is not row and all(original[k] == row[k] for k in ('content_hash','locator','text')),
                    'Duplicate reference is not the same extract')
    require(sources == expected, 'Source inventory does not match findings')
    files = validate(read_json((owner_dir / 'files-manifest.json').read_bytes()), {'files': objects,
                     'scope': {'const': 'NOT_OBSERVED' if context['batch_id'] else 'PINNED_LINK_HINTS'},
                     'downloads_observed': {'type': 'null'} if context['batch_id'] else number})
    if context['session_id']:
        completed = sum((item['file_lifecycle'] or {}).get('state') == 'COMPLETED' for item in files['files'])
        require(files['downloads_observed'] == completed, 'Download count differs from completed manifests')
    metrics_fields = ('findings', 'distinct_sources', 'duplicates', 'possible_conflicts', 'truncated_findings')
    metrics = validate(read_json((export / 'metrics.json').read_bytes()), {**dict.fromkeys(metrics_fields, number),
                       'network_requests': {'const': 0}})
    require([metrics[k] for k in metrics_fields] == [len(rows), len(sources), sum(bool(r['duplicate_of']) for r in rows),
            len(result['conflicts']), sum(r['truncated'] for r in rows)], 'Metrics differ from findings')
    events = [validate(read_json(line), {'event_id': {'type': 'string'}, 'objective_id': {'type': ['string','null']},
              'stage': {'const': 'ARCHIVE_REPORT'}, 'kind': {'enum': ['EXACT_QUOTE','EXTRACTIVE_SUMMARY','PARTIAL']},
              'source_recorded_at': {'type': ['string','null'], 'format': 'date-time'}, 'limitations': strings})
              for line in (export / 'events.jsonl').read_bytes().splitlines()]
    require([e['event_id'] for e in events] == ids, 'Event and finding order/identity differ')
    for event, row in zip(events, rows, strict=True):
        require(event['source_recorded_at'] == row['recorded_at'] and event['kind'] == row['kind']
                and event['objective_id'] == row['objective_id'] and event['limitations'] == row['limitations'],
                'Event disagrees with the referenced observation')
    return {'sha256_entries': len(actual_hashes), 'schema_checked_files': 7, 'claims': len(rows),
            'possible_conflicts': len(result['conflicts']), 'file_observations': len(files['files'])}


def reexports(demo):
    def files(root):
        return {p.relative_to(root).as_posix(): sha(p.read_bytes()) for p in root.rglob('*') if p.is_file()}
    counts = {}
    for original, repeated in [('session-export', 'restarted'), ('batch-export', 'batch-restarted')]:
        reference = files(demo / original)
        require(bool(reference) and reference == files(demo / repeated), 'Repeat export changed artifact bytes')
        counts[repeated] = len(reference)
    calls = read_json((demo / 'commands.json').read_bytes())
    windows = {c['export']: c for c in calls if 'export' in c}
    first, second = (windows[key] for key in ('restarted', 'second'))
    overlap = min(first['finished_ns'], second['finished_ns']) - max(first['started_ns'], second['started_ns'])
    require(overlap > 0, 'No observed overlap of the two CLI call intervals')
    return {'identical_files': counts, 'overlap_cli_call_ns': overlap}


def file_sample(demo, expect, schema, snapshots, edges, registry):
    """Corroborate the original HTML anchor and the independently published inert file bytes."""
    base = demo / 'session-export/sessions' / expect['session_id']
    items = read_json((base / 'files-manifest.json').read_bytes())['files']
    file_schema = {'$defs': schema['$defs'], '$ref': '#/$defs/file_observation'}
    validator = Draft202012Validator(file_schema, format_checker=schema_formats())
    for item in items:
        validator.validate(item)
    row, = [f for f in items if urlsplit(f['target_url']).path == '/notes.txt']
    record = row['file_lifecycle']
    require(row['session_id'] == expect['session_id'] and row['objective_id'] == expect['session_id'],
            'File hint belongs to another session')
    html = snapshots[row['snapshot_id']]
    require(row['snapshot_id'] == expect['index']['snapshot_id'] and html['page_id'] == row['source_page_id']
            and html['job_id'] == row['approved_source_id'] == expect['job_id'] and html['approved']
            and html['content_hash'] == row['content_hash'] and html['canonical_url'] == row['observed_url']
            and html['fetched_at'] == row['fetched_at'] and html['recorded_at'] == row['recorded_at']
            and html['source_kind'] == row['source_kind'] == 'MANUAL_IMPORT', 'HTML anchor source mismatch')
    raw_html = (demo / 'archive/objects' / (row['content_hash'] + '.html')).read_bytes()
    require(sha(raw_html) == row['content_hash'] == sha((demo / 'index-v1.html').read_bytes()), 'HTML blob mismatch')
    anchors = HtmlWitness(raw_html.decode('utf-8')).hrefs
    ordinal = row['locator']['anchor_ordinal']
    require(ordinal == 2 and row['anchor_ordinals'] == [ordinal], 'Unexpected fixture anchor range')
    target = urljoin(row['observed_url'], anchors[ordinal])
    require(target == row['target_url'] == edges[(row['snapshot_id'], ordinal)]['target_url'],
            'HTML href and stored observation disagree with the report')
    changed = HtmlWitness((demo / 'index-v2.html').read_text('utf-8')).hrefs
    require(target not in {urljoin(row['observed_url'], href) for href in changed}, 'Updated HTML retained the fixture link')
    registered, = [item for item in registry if item['file_id'] == record['file_id']]
    require(registered['state'] == record['state'] == 'COMPLETED' and record['operator_approved'] is True
            and registered['downloaded'] is True and registered['file_source_kind'] == 'APPROVED_STREAM_DOWNLOAD',
            'Report lifecycle differs from H2 controlled-file registry')
    require(registered['source_page_id'] == html['page_id'] and registered['job_id'] == html['job_id']
            and registered['target_url'] == target == registered['approval']['url']
            and registered['approval']['mime'] == registered['content_type'] == 'text/plain',
            'Registered approval/document has a different source, target or MIME')
    require(any(p['snapshot_id'] == row['snapshot_id'] and p['anchor_ordinal'] == ordinal and p['href'] == anchors[ordinal]
                for p in registered['provenance']), 'Registered publication lacks the pinned anchor provenance')
    name = registered['object']
    require(re.fullmatch(r'[a-f0-9-]{36}\.bin', name), 'Unexpected controlled-file object name')
    blob = demo / 'archive/file-objects' / name
    require(blob.is_file() and not blob.is_symlink() and blob.stat().st_size <= 1048576, 'Invalid controlled-file object')
    content = blob.read_bytes()
    require(content == b'Owned report attachment.\n' and len(content) == registered['size'] == record['recorded_bytes'],
            'Published bytes/size differ from the original fixture')
    require(sha(content) == registered['sha256'] == record['recorded_sha256'] != row['content_hash'],
            'Controlled-file digest was confused with its referring HTML digest')
    return {'html_snapshot_id': row['snapshot_id'], 'html_sha256': row['content_hash'],
            'anchor_ordinal': ordinal, 'target': target, 'file_bytes': len(content),
            'file_sha256': sha(content), 'content_type': registered['content_type'],
            'evidence_basis': record['basis'], 'recorded_state': record['state'],
            'confirmation': 'INDEPENDENT_READ_OF_CLOSED_REGISTRY_AND_BLOB; ONE_OWNED_GET_BEFORE_READBACK'}


def audit(args):
    started = time.perf_counter()
    schema = read_json((HERE / 'report_evidence_oracle.schema.json').read_bytes())
    Draft202012Validator.check_schema(schema)
    validator = Draft202012Validator(schema, format_checker=schema_formats())
    archive = args.archive.resolve()
    snapshots, edges, registry, catalog_sha = read_archive(archive, args.lib, args.java)
    original, revision = args.original.read_bytes(), args.revision.read_bytes()
    original_hash, revision_hash = sha(original), sha(revision)
    require(original_hash != revision_hash, 'Fixture did not change')
    quote = args.quote
    raw_text = HtmlWitness(original.decode('utf-8')).parts
    require(any(quote in part for part in raw_text), 'Known literal quote absent in original fixture text')
    known = [s for s in snapshots.values() if s['content_hash'] == original_hash
             and snapshots[s['latest_snapshot']]['content_hash'] == revision_hash]
    require(bool(known), 'Original and revised fixture are not successive versions of the same stored page')
    known_ids = {s['snapshot_id'] for s in known}
    approved_urls = {s['canonical_url'] for s in snapshots.values() if s['approved']}
    samples, digests, source_rows, fences, bundles = [], {}, [], [], {}
    parsed_docs = []
    demo = archive.parent
    expect = read_json((demo / 'expectations.json').read_bytes())
    require(expect['completed'] and expect['quote'] == quote, 'Incomplete or different fixture run')
    for export in args.exports:
        export = export.resolve()
        require(export.is_dir(), 'Missing export directory')
        markdown_text = {}
        for file in sorted(export.rglob('*')):
            if not file.is_file():
                continue
            digest_key = export.name + '/' + file.relative_to(export).as_posix()
            require(digest_key not in digests, 'Ambiguous export artifact')
            data = file.read_bytes()
            require(str(archive).encode('utf-8') not in data and b'"storage_location"' not in data,
                    'Public evidence exposes a local object path')
            digests[digest_key] = sha(data)
            if file.suffix == '.md':
                rendered, blocks = markdown(file, data.decode('utf-8'), export, approved_urls)
                markdown_text[file] = rendered
                parsed_docs.append(rendered)
                fences.extend(blocks)
            elif file.suffix == '.json':
                read_json(data)
            elif file.suffix == '.jsonl':
                for line in data.splitlines():
                    read_json(line)
        evidence_files = sorted(export.rglob('evidence.jsonl'))
        require(len(evidence_files) == 1, 'Expected a single owner per evidence bundle')
        for path in evidence_files:
            exported_rows = []
            for line in path.read_bytes().splitlines():
                row = read_json(line)
                assert_finding(row, validator, snapshots, edges, archive)
                require(path.parent.name == (row['session_id'] or row['batch_id']), 'Evidence in the wrong report')
                source_rows.append(row)
                exported_rows.append(row)
                if row['snapshot_id'] not in known_ids or quote not in (row['text'] or ''):
                    continue
                human = path.parent / 'research.md'
                require(quote in markdown_text[human], 'Known quote missing in standalone rendered Markdown')
                samples.append({'export': export.name, 'kind': row['kind'], 'objective_id': row['objective_id'],
                                'session_id': row['session_id'], 'batch_id': row['batch_id'],
                                'snapshot_id': row['snapshot_id'], 'page_id': row['page_id'],
                                'source_kind': row['source_kind'], 'approved_source_id': row['approved_source_id'],
                                'observed_url': row['observed_url'], 'content_hash': row['content_hash'],
                                'locator': row['locator'], 'quote': quote,
                                'route_hops': row['route']['hop_count'] if row['route'] else None})
            bundles[export.name] = check_bundle(export, path.parent, exported_rows)
    require(any(s['session_id'] and s['kind'] == 'EXACT_QUOTE' and (s['route_hops'] or 0) >= 1
                for s in samples), 'Need a pinned session quote with a real observed edge')
    require(any(s['batch_id'] for s in samples), 'Need independently pinned batch evidence')
    require(all(s['approved_source_id'] == expect['job_id'] for s in samples), 'Unexpected sampled job')
    session = next(r for r in source_rows if r['kind'] == 'EXACT_QUOTE' and r['text'] == quote
                   and r['session_id'] == expect['session_id'] and r['route']['path'])
    dissent = next(r for r in source_rows if r['session_id'] == session['session_id']
                   and r['content_hash'] == sha((demo / 'reply.html').read_bytes()))
    require('Редакция Ω не сохраняет исходный снимок.' in dissent['text'], 'Opposing excerpt was lost')
    result_file = demo / 'session-export/sessions' / session['session_id'] / 'result.json'
    conflicts = read_json(result_file.read_bytes())['conflicts']
    require(any(not pair['truth_determined'] and set(pair['findings']) == {session['finding_id'], dissent['finding_id']}
                for pair in conflicts), 'Disagreement is not linked to both observed findings')
    bindings = read_json((demo / 'bindings.json').read_bytes())
    submitted = read_json((demo / 'manifest.json').read_bytes())
    ids = [obj['id'] for obj in submitted['objectives']]
    batch = [r for r in source_rows if r['batch_id'] == expect['batch_id']]
    require([r['objective_id'] for r in batch] == ids == [b['id'] for b in bindings], 'Batch objective order or set changed')
    require(all((r['page_id'], r['snapshot_id']) == (b['page_id'], b['snapshot_id'])
                for r, b in zip(batch, bindings, strict=True)), 'Batch result differs from frozen binding')
    require(any(r['truncated'] for r in batch) and any(r['duplicate_of'] for r in batch),
            'Long extract or duplicate fixture lost its label')
    literal_code = any(chr(96) * 4 in text and '<img src="/never">' in text for text in parsed_docs)
    require(literal_code, 'Nested code markers or their literal content disappeared from rendered reports')
    counter = source_counter(demo, expect)
    rejected = negative_controls(session, validator, snapshots, edges, archive, revision_hash)
    repeated = reexports(demo)
    attachment = file_sample(demo, expect, schema, snapshots, edges, registry)
    return {'status': 'PASS', 'scope': 'CONTROLLED_HTML_FIXTURE_CLOSED_CATALOG_AND_EXPORTED_REPORTS',
            'platform': platform.platform(), 'elapsed_seconds': time.perf_counter() - started,
            'versions': {k: version(k) for k in ('markdown-it-py', 'jsonschema')},
            'catalog_sha256': catalog_sha, 'original_sha256': original_hash, 'revision_sha256': revision_hash,
            'findings_checked': len(source_rows), 'snapshots_checked': len(snapshots), 'stored_edges': len(edges),
            'markdown_fences': len(fences), 'literal_nested_code': literal_code, 'source_counter': counter,
            'negative_controls_rejected': rejected, 'batch_objective_order': ids,
            'opposing_snapshot': dissent['snapshot_id'], 'opposing_digest': dissent['content_hash'],
            'repeated_exports': repeated, 'file_candidate_and_publication': attachment,
            'sample': samples, 'bundle_checks': bundles, 'artifact_sha256': digests}


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--archive', type=Path, required=True)
    cli.add_argument('--exports', nargs='+', type=Path, required=True)
    cli.add_argument('--original', type=Path, required=True)
    cli.add_argument('--revision', type=Path, required=True)
    cli.add_argument('--quote', required=True)
    cli.add_argument('--lib', type=Path, default=ROOT / 'target/onionall/lib')
    cli.add_argument('--java', default='java')
    cli.add_argument('--output', type=Path, required=True)
    arguments = cli.parse_args()
    report = audit(arguments)
    with arguments.output.open('x', encoding='utf-8') as output:
        json.dump(report, output, indent=2, ensure_ascii=False, allow_nan=False)
        output.write('\n')
    print(f"{report['status']} ({report['findings_checked']} evidence records, {len(report['sample'])} sampled)")
