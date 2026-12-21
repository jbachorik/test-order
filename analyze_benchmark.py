#!/usr/bin/env python3
import sys
import json
import csv
from pathlib import Path

# Read the most recent chart.json
chart_path = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("target/bench-apfd/chart.json")
with open(chart_path) as f:
    data = json.load(f)

# Sort by order_time_pct_mean (lower is better - faster detection)
data_sorted = sorted(data, key=lambda x: x.get('order_time_pct_mean', 999))

print("=" * 100)
print("BENCHMARK RESULTS SUMMARY - Most Recent Run (2026-10-08)")
print("=" * 100)
print()
print("TOP PROJECTS BY IMPROVEMENT (by time-to-first-failure %)")
print("-" * 100)
print(f"{'Project':<25} {'Tests':<8} {'Patches':<10} {'Alpha %':<12} {'Order %':<12} {'Improvement':<15}")
print("-" * 100)

for repo_data in data_sorted[:15]:
    repo = repo_data['repo']
    n_tests = int(repo_data.get('n_tests', 0))
    n_patches = repo_data.get('n_patches', 0)
    alpha_time = repo_data.get('alpha_time_pct_mean', 0)
    order_time = repo_data.get('order_time_pct_mean', 0)
    improvement = alpha_time - order_time if alpha_time else 0
    
    print(f"{repo:<25} {n_tests:<8} {n_patches:<10} {alpha_time:<12.2f}% {order_time:<12.2f}% {improvement:<14.2f}%")

print()
print("=" * 100)
print("APFD SCORES (higher is better)")
print("-" * 100)
print(f"{'Project':<25} {'Alpha APFD':<15} {'Order APFD':<15} {'Improvement':<15}")
print("-" * 100)

for repo_data in data_sorted[:15]:
    repo = repo_data['repo']
    alpha_apfd = repo_data.get('alpha_apfd_mean', 0)
    order_apfd = repo_data.get('order_apfd_mean', 0)
    improvement = order_apfd - alpha_apfd if order_apfd else 0
    
    print(f"{repo:<25} {alpha_apfd:<14.2f} {order_apfd:<14.2f} {improvement:<14.2f}")

print()
print("=" * 100)
print(f"Total projects in benchmark: {len(data)}")
print()

# Find best demo candidates
print("=" * 100)
print("BEST CANDIDATES FOR LIVE DEMO")
print("=" * 100)

# Look for projects with:
# 1. Significant improvement in time-to-first-failure
# 2. Reasonable number of tests (not too small, not too large)
# 3. Multiple test patches
demo_candidates = []
for repo_data in data:
    repo = repo_data['repo']
    n_tests = int(repo_data.get('n_tests', 0))
    n_patches = repo_data.get('n_patches', 0)
    alpha_time = repo_data.get('alpha_time_pct_mean', 0)
    order_time = repo_data.get('order_time_pct_mean', 0)
    alpha_apfd = repo_data.get('alpha_apfd_mean', 0)
    order_apfd = repo_data.get('order_apfd_mean', 0)
    
    improvement_pct = (alpha_time - order_time) if alpha_time else 0
    apfd_improvement = (order_apfd - alpha_apfd) if order_apfd else 0
    
    # Score based on: improvement (50%), test count (20%), patches (20%), apfd improvement (10%)
    improvement_score = improvement_pct if improvement_pct > 0 else 0
    test_score = min(500, n_tests) / 500 * 100  # Optimal around 250-500 tests
    patch_score = min(10, n_patches) / 10 * 100
    apfd_score = apfd_improvement if apfd_improvement > 0 else 0
    
    total_score = improvement_score * 0.5 + test_score * 0.2 + patch_score * 0.2 + apfd_score * 0.1
    
    demo_candidates.append({
        'repo': repo,
        'n_tests': n_tests,
        'n_patches': n_patches,
        'alpha_time': alpha_time,
        'order_time': order_time,
        'improvement_pct': improvement_pct,
        'alpha_apfd': alpha_apfd,
        'order_apfd': order_apfd,
        'apfd_improvement': apfd_improvement,
        'score': total_score
    })

demo_candidates.sort(key=lambda x: x['score'], reverse=True)

print(f"{'Rank':<5} {'Project':<25} {'Score':<8} {'Time Improv':<12} {'APFD Gain':<12} {'Tests':<8} {'Patches':<8}")
print("-" * 100)

for i, candidate in enumerate(demo_candidates[:10], 1):
    print(f"{i:<5} {candidate['repo']:<25} {candidate['score']:<8.1f} "
          f"{candidate['improvement_pct']:<11.1f}% {candidate['apfd_improvement']:<11.1f} "
          f"{candidate['n_tests']:<8} {candidate['n_patches']:<8}")

print()
print("=" * 100)
