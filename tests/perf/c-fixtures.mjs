import assert from 'node:assert/strict'
import { mkdirSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { pathToFileURL } from 'node:url'
import { env, sha256, outputRoot } from './c-common.mjs'

/** NFR25 / P06：固定的有效 PNG、JPEG 基图，扩展为标准允许范围内的 5 MiB 文件。 */
export const P06_BYTES = 5_242_880
const PNG_BASE = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAANUlEQVR4nGPkyP7FgAoed7IyMDAwYRVFl4CLokggiyIk0EShEpiiDAwMjK+//McUxeIqOAAA6EsNAFH60G4AAAAASUVORK5CYII=',
  'base64',
)
const JPEG_BASE = Buffer.from(
  '/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAAIAAgDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwD0LwX4LTQolvr5VfU3XgdRAD2Hq3qfwHGSSiiuyvXnXm6lR3bOalSjSioQWh//2Q==',
  'base64',
)

const crcTable = Array.from({ length: 256 }, (_, n) => {
  let c = n
  for (let k = 0; k < 8; k++) c = (c & 1) ? 0xEDB88320 ^ (c >>> 1) : c >>> 1
  return c >>> 0
})
function crc32(bytes) {
  let crc = 0xFFFFFFFF
  for (const byte of bytes) crc = crcTable[(crc ^ byte) & 0xFF] ^ (crc >>> 8)
  return (crc ^ 0xFFFFFFFF) >>> 0
}
function pngChunk(type, data) {
  const name = Buffer.from(type, 'ascii')
  const length = Buffer.alloc(4)
  length.writeUInt32BE(data.length)
  const checksum = Buffer.alloc(4)
  checksum.writeUInt32BE(crc32(Buffer.concat([name, data])))
  return Buffer.concat([length, name, data, checksum])
}

export function pngAtSize(bytes = P06_BYTES) {
  assert.equal(PNG_BASE.subarray(0, 8).toString('hex'), '89504e470d0a1a0a')
  const iend = PNG_BASE.subarray(PNG_BASE.length - 12)
  assert.equal(iend.toString('hex'), '0000000049454e44ae426082')
  // 用新的 tEXt 块替换原来的 12 字节 IEND；IEND 会再追加回去，所以净增量为块头尾 12 字节 + 数据。
  const extra = bytes - PNG_BASE.length - 12
  assert.ok(extra >= 8, 'PNG 目标大小过小')
  const text = Buffer.alloc(extra, 0x41)
  Buffer.from('Comment\0', 'ascii').copy(text)
  return Buffer.concat([PNG_BASE.subarray(0, PNG_BASE.length - 12), pngChunk('tEXt', text), iend])
}

export function jpegAtSize(bytes = P06_BYTES) {
  assert.equal(JPEG_BASE.subarray(0, 2).toString('hex'), 'ffd8')
  assert.equal(JPEG_BASE.subarray(-2).toString('hex'), 'ffd9')
  let remaining = bytes - JPEG_BASE.length
  assert.ok(remaining >= 4, 'JPEG 目标大小过小')
  const parts = [JPEG_BASE.subarray(0, 2)]
  while (remaining > 0) {
    let total = Math.min(remaining, 65537)
    if (remaining - total > 0 && remaining - total < 4) total = remaining - 4
    const payload = total - 4
    const header = Buffer.from([0xFF, 0xFE, ((payload + 2) >> 8) & 0xFF, (payload + 2) & 0xFF])
    parts.push(header, Buffer.alloc(payload, 0x4A))
    remaining -= total
  }
  parts.push(JPEG_BASE.subarray(2))
  return Buffer.concat(parts)
}

export function makeP06Fixtures(directory = resolve(outputRoot, 'fixtures')) {
  mkdirSync(directory, { recursive: true })
  const png = pngAtSize()
  const jpeg = jpegAtSize()
  const pngPath = resolve(directory, 'p06-5mib.png')
  const jpegPath = resolve(directory, 'p06-5mib.jpg')
  writeFileSync(pngPath, png)
  writeFileSync(jpegPath, jpeg)
  return {
    directory, size: P06_BYTES,
    png: { path: pngPath, sha256: sha256(png) },
    jpeg: { path: jpegPath, sha256: sha256(jpeg) },
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const result = makeP06Fixtures(resolve(env.PERF_FIXTURE_DIR || resolve(outputRoot, 'fixtures')))
  console.log(JSON.stringify(result, null, 2))
}
