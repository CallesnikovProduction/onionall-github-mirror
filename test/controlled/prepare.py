"""Derive bounded HTTP fixture resources without modifying the root Flux graph."""
from pathlib import Path
import argparse


def topology(source, config_path='test/controlled/crawler-conf.yaml'):
    fetcher = 'className: "org.apache.stormcrawler.bolt.FetcherBolt"'
    if source.count('name: "crawler"') != 1 or source.count("\nspouts:\n") != 1 or source.count(fetcher) != 1:
        raise ValueError("Unexpected base Flux shape; inspect before deriving Controlled HTTP")
    override = ('    - resource: false\n      file: "' + config_path + '"\n'
                '      override: true\n\nspouts:\n')
    # The single-host Controlled HTTP run needs a cooldown that survives an empty work queue.
    # SimpleFetcherBolt retains per-host deadlines independently of queued tuples.
    return (source.replace('name: "crawler"', 'name: "crawler-controlled"', 1)
            .replace("spouts:\n", override, 1)
            .replace(fetcher, 'className: "org.apache.stormcrawler.bolt.SimpleFetcherBolt"', 1))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("run_dir", type=Path)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    destination = args.run_dir.resolve()
    if not destination.is_relative_to(root / ".runtime" / "controlled"):
        raise SystemExit("Output must stay in .runtime/controlled")
    destination.mkdir(parents=True, exist_ok=True)
    relative = destination.relative_to(root).as_posix()
    (destination / "topology.flux").write_text(
        topology((root / "crawler.flux").read_text(), relative + '/crawler-conf.yaml'), encoding="utf-8")
    (destination / 'crawler-conf.yaml').write_text(
        (root / 'test/controlled/crawler-conf.yaml').read_text(), encoding='utf-8')
    from deployment import stock_services
    import json
    (destination / 'deployment.json').write_text(
        json.dumps({'services': stock_services(root, destination)}, indent=2), encoding='utf-8')
