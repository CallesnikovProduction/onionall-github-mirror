"""Harness controls, independent of JVM and benchmark timings. No external requests.

Authors: Стефан Колесников, GPT-6.1 Sol.
"""
import os
import hashlib
import json
from pathlib import Path
import tempfile
import uuid
import unittest

from owner_c200_load import active_interval_peak, clone_archive, instant_nanos, percentiles, saturation, verify_corpus_manifest, CORPUS_BASE, check_arrival_origin


class C200LoadHarnessTest(unittest.TestCase):
    def test_open_arrival_oracle_rejects_old_origin_before_disk_setup(self):
        with self.assertRaisesRegex(AssertionError, 'PREDATES_SETUP'):
            check_arrival_origin([{'scheduled_ns': 10, 'sent_ns': 110}], 100)
        check_arrival_origin([{'scheduled_ns': 101, 'sent_ns': 110}, {'scheduled_ns': 151}], 100)

    def test_percentiles_keep_empty_unknown_and_include_tail_values(self):
        self.assertEqual({'p50': None, 'p95': None, 'p99': None}, percentiles([]))
        self.assertEqual({'p50': 50, 'p95': 95, 'p99': 99}, percentiles(range(1, 101)))
        self.assertEqual(1000, percentiles([1, 2, 1000])['p99'])

    def test_only_actual_32_accepted_plus_rejection_is_declared_capacity_saturation(self):
        self.assertEqual((False, True), saturation([{'outcome': 'REJECTED'}]))
        accepted = [{'outcome': 'CORRECT', 'task_id': str(i)} for i in range(32)]
        self.assertEqual((False, False), saturation(accepted))
        self.assertEqual((True, False), saturation(accepted + [{'outcome': 'REJECTED'}]))

    def test_clone_copies_h2_and_hardlinks_only_immutable_blob_files(self):
        with tempfile.TemporaryDirectory(prefix='c200-clone-') as temporary:
            root = Path(temporary)
            source = root / 'template'
            (source / 'objects').mkdir(parents=True)
            database = source / 'catalog.mv.db'; database.write_bytes(b'original-database')
            blob = source / 'objects/hash.html'; blob.write_bytes(b'immutable-source')
            destination = root / 'case'
            clone_archive(source, destination)
            self.assertFalse(os.path.samefile(database, destination / database.name))
            self.assertTrue(os.path.samefile(blob, destination / 'objects/hash.html'))
            (destination / database.name).write_bytes(b'case-database')
            self.assertEqual(b'original-database', database.read_bytes())

    def test_persisted_nanosecond_intervals_capture_overlap_without_sampling(self):
        base = '2026-11-29T10:00:00.'
        self.assertEqual(1, instant_nanos(base + '000000002Z') - instant_nanos(base + '000000001Z'))
        events = [{'started_at': base + '000000001Z', 'finished_at': base + '000000004Z'},
                  {'started_at': base + '000000002Z', 'finished_at': base + '000000003Z'},
                  {'started_at': base + '000000004Z', 'finished_at': base + '000000005Z'}]
        self.assertEqual(2, active_interval_peak(events))
        self.assertIsNone(active_interval_peak([]))

    def test_all_hash_verification_detects_postclose_corruption_without_rewriting(self):
        with tempfile.TemporaryDirectory(prefix='c200-hashes-') as temporary:
            root = Path(temporary); archive = root / 'archive'; (archive / 'objects').mkdir(parents=True)
            body = b'controlled-source'; digest = hashlib.sha256(body).hexdigest()
            blob = archive / 'objects' / (digest + '.html'); blob.write_bytes(body)
            manifest = json.dumps([{'index': 0, 'content_hash': digest, 'page_id': str(uuid.uuid4()),
                                    'snapshot_id': str(uuid.uuid4()), 'job_id': str(uuid.uuid4()), 'source_url': CORPUS_BASE + '0'}]).encode()
            (root / 'document-hashes.json').write_bytes(manifest)
            metadata = {'documents_manifest': 'document-hashes.json', 'documents_manifest_sha256': hashlib.sha256(manifest).hexdigest(),
                        'imported_documents': 1, 'requested_documents': 1}
            self.assertEqual(1, verify_corpus_manifest(archive, metadata)['documents_verified'])
            blob.write_bytes(b'corrupt')
            with self.assertRaisesRegex(AssertionError, 'digest mismatch'):
                verify_corpus_manifest(archive, metadata)
            self.assertEqual(b'corrupt', blob.read_bytes())


    def test_manifest_duplicate_page_identity_is_rejected(self):
        with tempfile.TemporaryDirectory(prefix='c200-duplicate-') as temporary:
            root = Path(temporary); archive = root / 'archive'; (archive / 'objects').mkdir(parents=True)
            body = b'controlled-source'; digest = hashlib.sha256(body).hexdigest()
            (archive / 'objects' / (digest + '.html')).write_bytes(body)
            page = str(uuid.uuid4()); job = str(uuid.uuid4())
            rows = [{'index': i, 'content_hash': digest, 'page_id': page, 'snapshot_id': str(uuid.uuid4()),
                     'job_id': job, 'source_url': CORPUS_BASE + str(i)} for i in range(2)]
            encoded = json.dumps(rows).encode(); (root / 'document-hashes.json').write_bytes(encoded)
            metadata = {'documents_manifest': 'document-hashes.json', 'documents_manifest_sha256': hashlib.sha256(encoded).hexdigest(),
                        'imported_documents': 2, 'requested_documents': 2}
            with self.assertRaisesRegex(AssertionError, 'duplicate page_id'):
                verify_corpus_manifest(archive, metadata)

if __name__ == '__main__':
    unittest.main()
