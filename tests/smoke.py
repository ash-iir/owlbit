"""Exercise the Android bundle using a clean profile. Pass --live to send a real test prompt."""
from pathlib import Path
import tempfile,subprocess,sys,json,zipfile
build=Path('build').resolve()
libs=build/'lib/arm64-v8a'
with tempfile.TemporaryDirectory(dir=build) as temp:
    root=Path(temp)
    for name in ['home','work','core']:(root/name).mkdir()
    with zipfile.ZipFile(build/'assets/engine.zip') as archive: archive.extractall(root/'core')
    env=dict(PATH='/system/bin',LD_LIBRARY_PATH=str(libs),HOME=str(root/'home'),TMPDIR=str(root/'home'),
             SHELL='/system/bin/sh',OPENCODE_RIPGREP_PATH=str(libs/'librg.so'),
             OPENCODE_DISABLE_AUTOUPDATE='1',OPENCODE_DISABLE_FFF='1',
             OPENCODE_DISABLE_PROJECT_CONFIG='1',OPENCODE_DISABLE_FILEWATCHER='1',
             OPENCODE_DISABLE_MODELS_FETCH='1',OPENCODE_MODELS_PATH=str(root/'core/models.json'))
    def run(*args):
        p=subprocess.run([libs/'libbun.so','--smol','--no-install','--no-env-file','--no-warnings',
            '--config='+str(root/'core/bunfig.toml'),root/'core/index.js',*args],
            env=env,cwd=root/'work',stdin=subprocess.DEVNULL,timeout=100,capture_output=True,text=True)
        if p.stderr: print(p.stderr[:1200])
        print(p.stdout[:1200])
        p.check_returncode()
        return p.stdout
    assert '2.6.6' in run('--version')
    assert 'opencode/' in run('models','--standalone')
    if '--live' in sys.argv:
        model='opencode/deepseek-v4.1-flash-free'
        def allow(action):
            return dict(action=action,resource='*',effect='allow')
        rules=[dict(action='*',resource='*',effect='deny'),allow('read'),allow('edit')]
        env['OPENCODE_CONFIG_CONTENT']=json.dumps(dict(model=model,permissions=rules))
        out=run('run','--standalone','--format','json','--agent','build','-m',model,'--',
                'Create result.txt with exactly the text Android and reply DONE.')
        assert (root/'work/result.txt').read_text().strip()=='Android'
        events=[json.loads(line) for line in out.splitlines() if line.startswith('{')]
        assert any(e.get('type')=='text' for e in events)
        print('Live OpenCode file creation passed.')
print('Bundled CLI and model discovery passed.')
