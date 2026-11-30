"""Validate provenance of an existing Android artifact before signing."""
import json
import os
from pathlib import Path
import re
import subprocess

from version import version


def run(*args):
    return subprocess.run(args, check=True, text=True, stdout=subprocess.PIPE).stdout


def validate(run_data, jobs, repo, tag, sha):
    if not re.fullmatch(r'v(?:0|[1-9][0-9]*)\.[0-9]+\.[0-9]+', tag):
        raise ValueError('A stable release tag is required')
    if (run_data.get('event') != 'push' or run_data.get('status') != 'completed'
            or run_data.get('path') != '.github/workflows/packages.yml'
            or run_data.get('head_branch') != tag or run_data.get('head_sha') != sha
            or (run_data.get('repository') or {}).get('full_name') != repo
            or (run_data.get('head_repository') or {}).get('full_name') != repo):
        raise ValueError('Source run does not match the trusted tag push and workflow')
    android = [job for job in jobs if job.get('name') == 'android']
    if len(android) != 1 or android[0].get('status') != 'completed' or android[0].get('conclusion') != 'success':
        raise ValueError('Source Android job was not successful')


def main():
    repo = os.environ['GITHUB_REPOSITORY']
    tag = os.environ['RELEASE_TAG']
    run_id = os.environ['SOURCE_RUN_ID']
    if not re.fullmatch(r'[1-9][0-9]*', run_id):
        raise ValueError('Invalid source run ID')
    if not re.fullmatch(r'v(?:0|[1-9][0-9]*)\.[0-9]+\.[0-9]+', tag):
        raise ValueError('A stable release tag is required')
    sha = run('git', 'rev-parse', '--verify', f'refs/tags/{tag}^{{commit}}').strip()
    run('git', 'merge-base', '--is-ancestor', sha, 'refs/remotes/origin/main')
    source = json.loads(run('gh', 'api', f'repos/{repo}/actions/runs/{run_id}'))
    pages = json.loads(run('gh', 'api', '--paginate', '--slurp',
                           f'repos/{repo}/actions/runs/{run_id}/jobs?per_page=100'))
    validate(source, [job for page in pages for job in page['jobs']], repo, tag, sha)
    manifest = Path(os.environ['RUNNER_TEMP']) / 'pdsync-source-manifest.xml'
    manifest.write_text(run('git', 'show', f'{sha}:android-app/AndroidManifest.xml'), encoding='utf-8')
    version(manifest=manifest, tag=tag)
    print(f'Validated run {run_id}, tag {tag}, commit {sha}, successful Android job')


if __name__ == '__main__':
    main()
