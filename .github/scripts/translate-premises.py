"""Translates into English the premises that have none, for the Import workflow.

For each series and movie with a premise but no English one, the premise in French, Portuguese,
Spanish or Dutch (the longest, when there are several) is translated with OPUS-MT (University of
Helsinki, CC BY 4.0, as packaged by Argos Translate) and written as premise.en, marked
ai_generated with the Wikipedia edition it came from and ai_model "opus-mt", so a better
translation can replace it later. A translation that looks wrong (much shorter or longer than its
source, repeating itself, or with markup) is left out and tried again next time. Locked entries are
left alone. Prints how many it wrote.

Usage: python translate-premises.py <repo> <models dir> [--limit N] [--minutes M]
The models dir is filled on first use (downloads checked against their SHA-256).
"""
import glob
import hashlib
import io
import json
import os
import re
import shutil
import sys
import time
import urllib.request
import zipfile

MODELS = {  # language: (download, SHA-256)
    'fr': ('https://argos-net.com/v1/translate-fr_en-1_9.argosmodel', '3b3052fee6bb1e8e8e632a26a723eb2a2c7710dfe73ba61ffd9b83e85d4f14c1'),
    'pt': ('https://argos-net.com/v1/translate-pt_en-1_9.argosmodel', 'ae76df6f650895c16f2b582065014fab496755ca846ecb19fae81d51f332a38e'),
    'es': ('https://argos-net.com/v1/translate-es_en-1_9.argosmodel', 'c54df2b62fceaf54a3ce5d97db6bf56efd7940063329f6778f4212d2acb370d4'),
    'nl': ('https://argos-net.com/v1/translate-nl_en-1_8.argosmodel', 'f49ac90c5812e0cb86a2858f4cfa61accec8709612728e6f805f0771c9a91e0e'),
}
MODEL_NAME = 'opus-mt'

# Wikipedia's leftovers in a premise: citation tags, footnote marks, [[ ]], brackets round a word.
CITATION = re.compile(
    r'\[(citation needed|carece de fontes|cita requerida|réf\. nécessaire|référence nécessaire|'
    r'refi?\. nec\.|bron\?|sic|\*|[0-9]{1,3}|[a-z])\]\??', re.I)


def clean(text):
    text = CITATION.sub('', text)
    text = text.replace('[[', '').replace(']]', '')
    text = re.sub(r"\[([^\W\d][\w'-]*(?: [\w'-]+)?)\]", r'\1', text)
    text = re.sub(r'[ \t]+([.,;:!?])', r'\1', text)
    return re.sub(r'[ \t]{2,}', ' ', text).strip()


def model_dir(models, lang):
    url, sha = MODELS[lang]
    target = os.path.join(models, lang)
    if os.path.isfile(os.path.join(target, 'model', 'model.bin')):
        return target
    request = urllib.request.Request(url, headers={'User-Agent': 'nitrate-metadata-db import'})
    data = urllib.request.urlopen(request, timeout=600).read()
    if hashlib.sha256(data).hexdigest() != sha:
        raise SystemExit(f'The {lang} model download is not the one expected; not used.')
    partial = target + '.part'  # unpacked aside, then moved in whole
    shutil.rmtree(partial, ignore_errors=True)
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        for info in z.infolist():
            parts = info.filename.split('/', 1)
            if len(parts) < 2 or not parts[1] or info.is_dir() or parts[1].startswith('stanza/'):
                continue
            path = os.path.join(partial, *parts[1].split('/'))
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, 'wb') as f:
                f.write(z.read(info))
    shutil.rmtree(target, ignore_errors=True)
    os.replace(partial, target)
    return target


class Translator:
    """One model: SentencePiece models (French, Portuguese, Dutch) or Moses and BPE ones (Spanish)."""

    def __init__(self, path, lang):
        import ctranslate2
        # Full precision: the compressed (int8) setting breaks the BPE models.
        self.tl = ctranslate2.Translator(os.path.join(path, 'model'), device='cpu', compute_type='float32')
        if os.path.isfile(os.path.join(path, 'bpe.model')):
            from sacremoses import MosesDetokenizer, MosesTokenizer
            from subword_nmt.apply_bpe import BPE
            with open(os.path.join(path, 'bpe.model'), encoding='utf-8') as codes:
                bpe = BPE(codes)
            tokenizer, detokenizer = MosesTokenizer(lang), MosesDetokenizer('en')
            self.encode = lambda s: bpe.process_line(
                tokenizer.tokenize(s, escape=True, aggressive_dash_splits=True, return_str=True)).split()
            self.decode = lambda t: detokenizer.detokenize(' '.join(t).replace('@@ ', '').replace('@@', '').split(), unescape=True)
        else:
            import sentencepiece
            sp = sentencepiece.SentencePieceProcessor(model_file=os.path.join(path, 'sentencepiece.model'))
            self.encode = lambda s: sp.encode(s, out_type=str)
            self.decode = lambda t: ''.join(t).replace('\u2581', ' ').strip()

    def __call__(self, text):
        paragraphs = []
        for para in text.split('\n'):
            if not para.strip():
                paragraphs.append('')
                continue
            sentences = [s for s in re.split(r'(?<=[.!?…»”"])\s+(?=[«"“¿¡A-ZÀ-ÖØ-Ý0-9])', para.strip()) if s]
            results = self.tl.translate_batch([self.encode(s) for s in sentences], beam_size=4, max_decoding_length=400)
            words = [self.decode(r.hypotheses[0]).strip() for r in results]
            paragraphs.append(' '.join(w for w in words if w))
        text = '\n'.join(paragraphs)
        text = re.sub(r'\n{3,}', '\n\n', text)
        return re.sub(r'[ \t]{2,}', ' ', text).strip()


NUMBER = re.compile(r'\d{1,3}(?:[ ,.\u202f\u00a0]\d{3})+(?!\d)|\d+')
ROMAN = re.compile(r'\b[IVXLC]{1,6}(?=e\b|er\b|ème\b|º|\b)')


def numbers(text):
    return {re.sub(r'[ ,.\u202f\u00a0]', '', m) for m in NUMBER.findall(text)}


def roman(text):
    values = {'I': 1, 'V': 5, 'X': 10, 'L': 50, 'C': 100}
    found = set()
    for m in ROMAN.findall(text):
        v = [values[c] for c in m]
        found.add(str(sum(-a if b > a else a for a, b in zip(v, v[1:] + [0]))))
    return found


def looks_wrong(source, english):
    """Why a translation can't be used, or None. The same number check as review's (tools AiCheck.kt)."""
    if not english:
        return 'empty'
    if '\u2581' in english or '<' in english or '[' in english:
        return 'markup'
    ratio = len(english) / max(1, len(source))
    if ratio < 0.6 or ratio > 1.7:
        return f'{ratio:.2f} times the length of its source'
    if re.search(r'(\S)\1{7,}', english):
        return 'a character repeated'
    words = english.lower().split()
    grams = [' '.join(words[i:i + 4]) for i in range(len(words) - 3)]
    counts = [grams.count(g) for g in set(grams)]
    if any(c >= 4 for c in counts) or sum(c >= 3 for c in counts) >= 2:  # a loop, not a source's echo
        return 'repeating itself'
    extra = numbers(english) - numbers(source) - roman(source)
    # Numbers sources write in words come out as digits: ages and counts ("dix-sept ans"), round
    # thousands ("dix mille") and decades ("les années 70", the 1970s). Other numbers must be there.
    decades = {m for m in re.findall(r'\b((?:19|20)\d0)s\b', english)}
    extra = {n for n in extra if not (int(n) <= 100 or (int(n) % 1000 == 0 and int(n) <= 1000000) or n in decades)}
    if extra:
        return 'numbers not in its source: ' + ', '.join(sorted(extra))
    return None


def main():
    args = sys.argv[1:]
    repo, models = args[0], args[1]
    limit = int(args[args.index('--limit') + 1]) if '--limit' in args else 400
    deadline = time.time() + 60 * (float(args[args.index('--minutes') + 1]) if '--minutes' in args else 15)
    locks = json.load(open(os.path.join(repo, 'governance', 'locks.json'), encoding='utf-8'))
    locked = set(locks) if isinstance(locks, dict) else {lock.get('id') for lock in locks}

    work = []
    for path in sorted(glob.glob(os.path.join(repo, 'data', 'series', '*', '*.json'))
                       + glob.glob(os.path.join(repo, 'data', 'movies', '*', '*.json'))):
        entry = json.load(open(path, encoding='utf-8'))
        premise = entry.get('premise') or {}
        if not premise or 'en' in premise or entry['id'] in locked:
            continue
        sources = {s.get('source') for s in entry.get('sources') or []}
        langs = [lang for lang in premise if lang in MODELS and f'wikipedia:{lang}' in sources]
        if langs:
            work.append((path, max(langs, key=lambda lang: len(premise[lang]))))
    work = work[:limit]

    translators, written, skipped = {}, 0, 0
    for path, lang in work:
        if time.time() > deadline:
            break
        if lang not in translators:
            translators[lang] = Translator(model_dir(models, lang), lang)
        entry = json.load(open(path, encoding='utf-8'))
        source = clean(entry['premise'][lang])
        english = translators[lang](source)
        why = looks_wrong(source, english)
        if why:
            print(f"{entry['id']}: left out ({why})")
            skipped += 1
            continue
        entry['premise'] = dict(sorted({**entry['premise'], 'en': english}.items()))
        provenance = {**(entry.get('provenance') or {}),
                      'premise.en': {'source': f'wikipedia:{lang}', 'ai_generated': True, 'ai_model': MODEL_NAME}}
        entry['provenance'] = dict(sorted(provenance.items()))
        with open(path, 'w', encoding='utf-8', newline='\n') as f:
            f.write(json.dumps(entry, ensure_ascii=False, indent=2) + '\n')
        written += 1
    print(f'Premises translated into English: {written} of {len(work)} waiting'
          + (f' ({skipped} left out as doubtful)' if skipped else '') + '.')


if __name__ == '__main__':
    main()
