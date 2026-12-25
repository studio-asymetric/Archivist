#!/usr/bin/env python3
"""Makes the Slovak page, website/sk/index.html, from website/index.html and the texts in sk.txt.
Run it after every change to the English page. It stops and names any text that has no line in sk.txt."""
import re
from pathlib import Path

here = Path(__file__).parent
texts = {}
for line in (here / 'sk.txt').read_text('utf-8').splitlines():
    if line and not line.startswith('#'):
        english, slovak = re.fullmatch(r'(.+?) =(?: (.*))?', line).groups()
        texts[english] = slovak or english
# Names and licences that are the same in every language.
same = re.compile(r'[\d.,: ×→%·MGB]*|x265|Media3|Google|Jetpack Compose|AndroidX|Kotlin|SQLite|Guava|LLVM|Strichpunkt Sans|three\.js|MIT|Roboto|esbuild|'
                  r'Evan Wallace|Playwright|Microsoft|Coolify|Node\.js|Nodemailer|Andris Reinman|Gradle|CMake|BSD 3-Clause|Ninja|OpenJDK|JUnit|Git|GPL 2|'
                  r'Claude|Anthropic|GitHub, Inc\.|Android SDK|Apache 2\.0|EN|SK|✓.*')
missing, used = [], set()

def translate(text):
    core = text.strip()
    text, core = text.replace('\u00a0', ' '), core.replace('\u00a0', ' ')
    if core in texts:
        used.add(core)
        # A number stays on the same line as its unit, and a short word with the next one.
        slovak = re.sub(r'(?<=\d) (?=[%GM×])', '\u00a0', texts[core])
        slovak = re.sub(r'(?<![^\s(])([aikosuvzAIKOSUVZ]) (?=\S)', '\\1\u00a0', slovak)
        return text.replace(core, slovak)
    if not same.fullmatch(core):
        missing.append(core)
    return text

page = (here / '../website/index.html').read_text('utf-8')
page = re.sub(r'(<meta (?:name="(?:description|claude:search)"|property="og:(?:title|description|image:alt|site_name)") content=")([^"]*)', lambda m: m[1] + translate(m[2]), page)
page = re.sub(r'((?:alt|aria-label)=")([^"]+)', lambda m: m[1] + translate(m[2]), page)
page = re.sub(r'>([^<>]+)(?=<)', lambda m: '>' + translate(m[1]) if m[1].strip() else m[0], page)
if missing:
    raise SystemExit('No Slovak text for:\n' + '\n'.join(missing))
for unused in texts.keys() - used:
    print('Not on the page any more:', unused)

page = page.replace('<html lang="en">', '<html lang="sk">', 1)
page = re.sub(r'(src|href)="(?!https?:|#|sk/|\./)', r'\1="../', page)
page = page.replace('<a href="./" lang="en" aria-current="true">', '<a href="../" lang="en">').replace('<a href="sk/" lang="sk">', '<a href="./" lang="sk" aria-current="true">')
page = page.replace('rel="canonical" href="https://archivist.asymetric.studio/"', 'rel="canonical" href="https://archivist.asymetric.studio/sk/"')
page = page.replace('property="og:url" content="https://archivist.asymetric.studio/"', 'property="og:url" content="https://archivist.asymetric.studio/sk/"')
page = page.replace('studio/share.jpg', 'studio/share-sk.jpg').replace('content="en_GB"', 'content="sk_SK"')
out = here / '../website/sk/index.html'
out.parent.mkdir(exist_ok=True)
out.write_text(page.replace('<head>', '<head>\n<!-- Made by website-source/sk.py. Change ../index.html or sk.txt instead. -->', 1), 'utf-8')
