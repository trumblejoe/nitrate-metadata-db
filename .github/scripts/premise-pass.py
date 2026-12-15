"""The daily premise pass (docs/premise-pass.md): lists the premises to write in English, then applies them.

    python3 -I .github/scripts/premise-pass.py list <work dir> [--max N]
        Writes <work dir>/in<k>.json, up to 50 entries each: every series and movie with a premise but
        no English one (locked entries left out), as {id, file, title, lang, text}, the text being the
        longest premise it has, with Wikipedia's leftovers (citation tags, footnote marks) removed.
        Prints how many.

    python3 -I .github/scripts/premise-pass.py apply <work dir>
        Reads <work dir>/out<k>.json ([{id, en}]) for each in<k>.json, checks each English premise and
        writes those that pass as premise.en, marked ai_generated with the Wikipedia edition the source
        came from. Prints what it wrote and what it left out, and why.
"""
import glob
import json
import os
import re
import sys

CITATION = re.compile(
    r'\[(citation needed|clarification needed|source needed|when\?|who\?|sic|\*|[0-9]{1,3}|[a-z]|update needed|'
    r'carece de fontes|cita requerida|réf\. nécessaire|référence nécessaire|citazione necessaria|senza fonte|'
    r'bron\?|Quelle\?|forrás\?|källa behövs|zdroj\?|potřebný zdroj)\]\??', re.I)
# Wikipedia editions whose language tag differs from the edition (data/sources.json, Import.kt).
TAGS = {'no': 'nb'}
EDITIONS = {tag: edition for edition, tag in TAGS.items()}


def clean(text):
    text = CITATION.sub('', text)
    text = text.replace('[[', '').replace(']]', '')
    text = re.sub(r"\[([^\W\d][\w'-]*(?: [\w'-]+)?)\]", r'\1', text)
    text = re.sub(r'[ \t]+([.,;:!?])', r'\1', text)
    return re.sub(r'[ \t]{2,}', ' ', text).strip()


def entries(repo):
    for path in sorted(glob.glob(os.path.join(repo, 'data', 'series', '*', '*.json'))
                       + glob.glob(os.path.join(repo, 'data', 'movies', '*', '*.json'))):
        yield path, json.load(open(path, encoding='utf-8'))


def locked_ids(repo):
    locks = json.load(open(os.path.join(repo, 'governance', 'locks.json'), encoding='utf-8'))
    return set(locks) if isinstance(locks, dict) else {lock.get('id') for lock in locks}


def list_work(repo, work, limit):
    os.makedirs(work, exist_ok=True)
    locked = locked_ids(repo)
    items = []
    for path, entry in entries(repo):
        premise = entry.get('premise') or {}
        if not premise or 'en' in premise or entry['id'] in locked:
            continue
        sources = {s.get('source') for s in entry.get('sources') or []}
        langs = [lang for lang in premise if f'wikipedia:{EDITIONS.get(lang, lang)}' in sources]
        if not langs:
            continue
        lang = max(langs, key=lambda tag: len(premise[tag]))
        titles = entry.get('title') or {}
        title = titles.get('en') or entry.get('original_title') or next(iter(titles.values()), entry['id'])
        items.append({'id': entry['id'], 'file': os.path.relpath(path, repo).replace('\\', '/'),
                      'title': title, 'lang': lang, 'text': clean(premise[lang])})
    items = items[:limit]
    for old in glob.glob(os.path.join(work, 'in*.json')) + glob.glob(os.path.join(work, 'out*.json')):
        os.remove(old)
    for k in range(0, len(items), 50):
        with open(os.path.join(work, f'in{k // 50}.json'), 'w', encoding='utf-8') as f:
            json.dump(items[k:k + 50], f, ensure_ascii=False, indent=1)
    print(f'{len(items)} premises to write in English, in {(len(items) + 49) // 50} files.')


def problem(item, english):
    if not isinstance(english, str) or not english.strip():
        return 'missing or empty'
    if english.strip() == item['text'].strip():
        return 'not translated'
    if english != english.strip():
        return 'starts or ends with spaces'
    ratio = len(english) / max(1, len(item['text']))
    if ratio < 0.5 or ratio > 1.8:
        return f'{ratio:.2f} times the length of its source'
    if re.search(r'(^|\n)\s*(#|\*\*|- )|translated from|translation:|\[|\]|<|\bhttps?:', english, re.I):
        return 'markup, a link or a note'
    return None


def apply(repo, work):
    written, left_out = 0, []
    for in_file in sorted(glob.glob(os.path.join(work, 'in*.json'))):
        out_file = os.path.join(os.path.dirname(in_file), 'out' + os.path.basename(in_file)[2:])
        answers = {}
        if os.path.exists(out_file):
            try:
                answers = {a['id']: a.get('en') for a in json.load(open(out_file, encoding='utf-8'))}
            except (ValueError, KeyError, TypeError) as e:
                left_out.append(f'{os.path.basename(out_file)}: not valid JSON ({e})')
        for item in json.load(open(in_file, encoding='utf-8')):
            english = answers.get(item['id'])
            english = clean(english) if isinstance(english, str) else english
            why = problem(item, english)
            if why:
                left_out.append(f"{item['id']} ({item['title']}): {why}")
                continue
            path = os.path.join(repo, item['file'])
            entry = json.load(open(path, encoding='utf-8'))
            premise = entry.get('premise') or {}
            if 'en' in premise or item['lang'] not in premise:
                continue  # changed since the list was made
            entry['premise'] = dict(sorted({**premise, 'en': english}.items()))
            provenance = {**(entry.get('provenance') or {}),
                          'premise.en': {'source': 'wikipedia:' + EDITIONS.get(item['lang'], item['lang']), 'ai_generated': True}}
            entry['provenance'] = dict(sorted(provenance.items()))
            with open(path, 'w', encoding='utf-8', newline='\n') as f:
                f.write(json.dumps(entry, ensure_ascii=False, indent=2) + '\n')
            written += 1
    print(f'{written} English premises written; {len(left_out)} left out.')
    for line in left_out:
        print('  left out:', line)


if __name__ == '__main__':
    command, repo_work = sys.argv[1], sys.argv[2]
    repo = os.getcwd()
    if command == 'list':
        limit = int(sys.argv[sys.argv.index('--max') + 1]) if '--max' in sys.argv else 600
        list_work(repo, repo_work, limit)
    elif command == 'apply':
        apply(repo, repo_work)
    else:
        sys.exit(__doc__)
