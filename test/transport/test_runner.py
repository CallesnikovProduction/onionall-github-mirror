"""Native orchestration contracts without starting infrastructure or trusting fake acceptance."""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

ROOT=Path(__file__).resolve().parents[2]
spec=importlib.util.spec_from_file_location('transport_runner',ROOT/'scripts/runners/tor_acceptance_runner.py')
transport_runner=importlib.util.module_from_spec(spec)
spec.loader.exec_module(transport_runner)


class RunnerContractTest(unittest.TestCase):
    def runner(self,path):
        runner=transport_runner.Runner.__new__(transport_runner.Runner)
        runner.environment={}
        runner.jdk_tools={}
        runner.path=path
        runner.project='onionall-test'
        runner.started=True
        runner.exit_code=1
        runner.failed_stage='startup.log'
        runner.compose=['docker','compose']
        return runner

    def test_cleanup_checks_every_retained_volume_and_keeps_failure_stage(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory);runner=self.runner(path)
            def result(args,*unused,**kwargs):
                text=''
                if args[:3]==['docker','volume','inspect']:
                    self.assertEqual(args[3:],['onionall-test_frontier-data','onionall-test_tor-state','onionall-test_onion-state'])
                    text='[{"Name":"onionall-test_frontier-data"},{"Name":"onionall-test_tor-state"},{"Name":"onionall-test_onion-state"}]'
                return subprocess.CompletedProcess(args,0,stdout=text,stderr='')
            runner.command=result
            runner.dc=lambda args,*unused,**kwargs:subprocess.CompletedProcess(args,0,stdout='',stderr='')
            runner.cleanup()
            import json
            cleanup=json.loads((path/'cleanup.json').read_text())
            self.assertTrue(all(cleanup['retained_volumes'].values()))
            self.assertEqual(json.loads((path/'runner-state.json').read_text())['failed_line'],'startup.log')

    def test_missing_volume_is_not_reported_retained(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory);runner=self.runner(path)
            def result(args,*unused,**kwargs):
                text='[{"Name":"onionall-test_frontier-data"}]' if args[:3]==['docker','volume','inspect'] else ''
                return subprocess.CompletedProcess(args,0,stdout=text,stderr='')
            runner.command=result
            runner.dc=lambda args,*unused,**kwargs:subprocess.CompletedProcess(args,0,stdout='',stderr='')
            runner.cleanup()
            import json
            cleanup=json.loads((path/'cleanup.json').read_text())
            self.assertFalse(cleanup['volume_retained'])
            self.assertFalse(cleanup['retained_volumes']['onion-state'])

    def test_log_timeout_does_not_skip_owned_cleanup_or_replace_original_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            runner = self.runner(path)
            commands = []

            def compose(args, *unused, **kwargs):
                commands.append((args, kwargs.get('timeout')))
                if args[0] == 'logs':
                    raise subprocess.TimeoutExpired(args, 45)
                return subprocess.CompletedProcess(args, 0, stdout='', stderr='')

            def command(args, *unused, **kwargs):
                volumes = [{'Name': name} for name in args[3:]] if args[:3] == ['docker', 'volume', 'inspect'] else []
                return subprocess.CompletedProcess(args, 0, stdout=json.dumps(volumes) if volumes else '', stderr='')

            runner.dc = compose
            runner.command = command
            runner.cleanup()
            self.assertEqual([(['logs', '--no-color'], 45), (['down', '--timeout', '60'], 80), (['ps', '-aq'], 20)],
                             commands)
            cleanup = json.loads((path / 'cleanup.json').read_text())
            self.assertTrue(cleanup['containers_removed'])
            self.assertEqual('TimeoutExpired', cleanup['logs_failure'])
            self.assertEqual('startup.log', json.loads((path / 'runner-state.json').read_text())['failed_line'])

    def test_jdk25_selected_consistently(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory);runner=self.runner(path)
            binpath=path/'jdk/bin';binpath.mkdir(parents=True)
            for name in ('java','javac','jar'):(binpath/(name+('.exe' if os.name=='nt' else ''))).touch()
            runner.environment['JAVA_HOME']=str(binpath.parent)
            def version(args,**kwargs):
                name=Path(args[0]).stem
                value='openjdk version "25.0.5"' if name=='java' else name+' 25.0.5'
                return subprocess.CompletedProcess(args,0,stdout=value,stderr='')
            with patch.object(transport_runner.subprocess,'run',side_effect=version):
                runner.validate_toolchain()
            import json
            self.assertEqual(25,json.loads((path/'toolchain.json').read_text())['compile_release'])

    def test_jdk_mismatch_rejected_before_docker(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory);runner=self.runner(path)
            binpath=path/'jdk/bin';binpath.mkdir(parents=True)
            for name in ('java','javac','jar'):(binpath/(name+('.exe' if os.name=='nt' else ''))).touch()
            runner.environment['JAVA_HOME']=str(binpath.parent)
            def version(args,**kwargs):
                name=Path(args[0]).stem
                text='openjdk version "17.0.1"' if name=='java' else name+' '+('21.0.1' if name=='javac' else '17.0.1')
                return subprocess.CompletedProcess(args,0,stdout=text,stderr='')
            with patch.object(transport_runner.subprocess,'run',side_effect=version):
                with self.assertRaisesRegex(RuntimeError,'same JDK'):
                    runner.validate_toolchain()


class ControlledRegressionContractTest(unittest.TestCase):
    def runner(self, root):
        runner=transport_runner.Runner.__new__(transport_runner.Runner)
        runner.environment={'ONIONALL_HTTP_PROJECT_NAME':'existing-parent-value'}
        runner.path=root/'transport';runner.path.mkdir()
        runner.project='onionall-test'
        runner.cached_images=True
        return runner

    def test_selected_storm_candidate_is_passed_to_child_and_environment_restored(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);runner=self.runner(root)
            image='onionall-storm:3.1.0-jre25-cleanup1'
            runner.environment.update(ONIONALL_STORM_IMAGE=image)
            def child(args,log,**kwargs):
                self.assertEqual(image,runner.environment['ONIONALL_STORM_IMAGE'])
                evidence=root/'.runtime/controlled'/ (runner.project+'-controlled');evidence.mkdir(parents=True)
                (evidence/'result.json').write_text('{"assertions_passed":true}')
                return subprocess.CompletedProcess(args,0)
            runner.command=child
            with patch.object(transport_runner,'ROOT',root):runner.run_controlled_regression()
            self.assertEqual('existing-parent-value',runner.environment['ONIONALL_HTTP_PROJECT_NAME'])
            self.assertEqual(image,runner.environment['ONIONALL_STORM_IMAGE'])

    def test_failed_child_preserves_image_failure_before_checking_result(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);runner=self.runner(root)
            def child(args,log,**kwargs):
                self.assertEqual('onionall-test-controlled',runner.environment['ONIONALL_HTTP_PROJECT_NAME'])
                self.assertEqual('1',runner.environment['ONIONALL_HTTP_CACHED_IMAGES'])
                (runner.path/log).write_text('failed to resolve reference: network is unreachable')
                return subprocess.CompletedProcess(args,17)
            runner.command=child
            with patch.object(transport_runner,'ROOT',root):
                with self.assertRaisesRegex(RuntimeError,'controlled regression exited 17'):
                    runner.run_controlled_regression()
            evidence=json.loads((runner.path/'controlled-regression.json').read_text())
            self.assertEqual(17,evidence['exit_code'])
            self.assertEqual('image-resolution',evidence['failure_kind'])
            self.assertFalse(evidence['result_present'])
            self.assertEqual(str(root/'.runtime/controlled/onionall-test-controlled'),evidence['evidence_directory'])
            self.assertEqual({'ONIONALL_HTTP_PROJECT_NAME':'existing-parent-value'},runner.environment)

    def test_daemon_registry_get_failure_is_classified_without_manifest_marker(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);runner=self.runner(root)
            def child(args,log,**kwargs):
                (runner.path/log).write_text('Error response from daemon: Get "https://registry-1.docker.io/v2/": network is unreachable')
                return subprocess.CompletedProcess(args,1)
            runner.command=child
            with patch.object(transport_runner,'ROOT',root):
                with self.assertRaisesRegex(RuntimeError,'controlled regression exited 1'):runner.run_controlled_regression()
            self.assertEqual('image-resolution',json.loads((runner.path/'controlled-regression.json').read_text())['failure_kind'])

    @unittest.skipIf(os.name == 'nt', 'Bash runner test; Windows regex parity checked separately')
    def test_unsafe_compose_project_names_are_rejected_before_any_docker_operation(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);(root/'scripts/runners').mkdir(parents=True);(root/'target').mkdir()
            (root/'scripts/runners/run-controlled-crawl.sh').write_text((ROOT/'scripts/runners/run-controlled-crawl.sh').read_text())
            (root/'target/onionall-brawler.jar').write_bytes(b'test-only')
            tools=root/'tools';tools.mkdir()
            for command in ('docker','javac','jar'):
                executable=tools/command
                executable.write_text('#!/bin/sh\necho unexpected-tool-execution >&2\nexit 97\n')
                executable.chmod(0o755)
            for name in ('postgres','other-project','onionall-controlled-anything',
                         'onionall-controlled-012345abcdef/path','onionall-transport-012345abcdef'):
                env=dict(os.environ,ONIONALL_HTTP_PROJECT_NAME=name,PYTHON=os.sys.executable,
                         JAVA_HOME=str(root),PATH=str(tools)+os.pathsep+os.environ.get('PATH',''))
                # Select tools from PATH, not inherited JAVA_HOME.
                env.pop('JAVA_HOME',None)
                result=subprocess.run(['bash',str(root/'scripts/runners/run-controlled-crawl.sh')],env=env,capture_output=True,text=True,timeout=3)
                self.assertEqual(2,result.returncode,result.stderr)
                self.assertIn('Invalid ONIONALL_HTTP_PROJECT_NAME',result.stderr)
                self.assertNotIn('unexpected-tool-execution',result.stderr)

    def test_both_platforms_use_narrow_project_names_and_cached_pull_policy(self):
        bash=(ROOT/'scripts/runners/run-controlled-crawl.sh').read_text();powershell=(ROOT/'scripts/runners/run-controlled-crawl.ps1').read_text()
        expected='^(onionall-controlled-[a-f0-9]{12}|onionall-transport-[a-f0-9]{12}-controlled)$'
        self.assertIn(expected,bash);self.assertIn(expected,powershell)
        self.assertIn('ONIONALL_HTTP_CACHED_IMAGES',bash);self.assertIn('ONIONALL_HTTP_CACHED_IMAGES',powershell)
        self.assertIn('ONIONALL_PULL_POLICY=never',bash)
        self.assertIn("if ($cachedImages) { 'never' }",powershell)
        deployment=(ROOT/'test/controlled/deployment.py').read_text()
        self.assertIn("'frontier-init'", deployment)
        self.assertIn("'frontier'", deployment)

    def test_success_uses_allocated_evidence_not_mtimes_or_other_results(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);runner=self.runner(root)
            unrelated=root/'.runtime/controlled/unrelated';unrelated.mkdir(parents=True)
            (unrelated/'result.json').write_text('{}')
            def child(args,log,**kwargs):
                evidence=root/'.runtime/controlled'/runner.environment['ONIONALL_HTTP_PROJECT_NAME']
                evidence.mkdir();(evidence/'result.json').write_text('{}')
                return subprocess.CompletedProcess(args,0)
            runner.command=child
            with patch.object(transport_runner,'ROOT',root):runner.run_controlled_regression()
            record=json.loads((runner.path/'controlled-regression.json').read_text())
            self.assertEqual(0,record['exit_code']);self.assertTrue(record['result_present'])
            self.assertTrue(record['evidence_directory'].endswith('onionall-test-controlled'))

    def test_exit_zero_without_result_is_explicit_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);runner=self.runner(root)
            runner.command=lambda args,*a,**k:subprocess.CompletedProcess(args,0)
            with patch.object(transport_runner,'ROOT',root):
                with self.assertRaisesRegex(RuntimeError,'exited 0 without result.json'):
                    runner.run_controlled_regression()

    def test_existing_child_evidence_is_never_reused(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);runner=self.runner(root)
            (root/'.runtime/controlled/onionall-test-controlled').mkdir(parents=True)
            with patch.object(transport_runner,'ROOT',root):
                with self.assertRaisesRegex(RuntimeError,'Refusing to reuse'):
                    runner.run_controlled_regression()

    def test_failed_spawn_preserves_failure_and_restores_environment(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);runner=self.runner(root)
            runner.command=lambda *a,**k:(_ for _ in ()).throw(OSError('shell unavailable'))
            with patch.object(transport_runner,'ROOT',root):
                with self.assertRaisesRegex(OSError,'shell unavailable'):runner.run_controlled_regression()
            record=json.loads((runner.path/'controlled-regression.json').read_text())
            self.assertIsNone(record['exit_code']);self.assertIn('shell unavailable',record['blocker'])
            self.assertEqual({'ONIONALL_HTTP_PROJECT_NAME':'existing-parent-value'},runner.environment)
