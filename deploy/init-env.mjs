import { randomBytes } from 'node:crypto'
import { writeFileSync } from 'node:fs'

const secret = () => randomBytes(32).toString('hex')
const settings = [
  'DB_NAME=driveflow', 'DB_USER=driveflow', 'DB_PORT=3306',
  'DB_PASSWORD=' + secret(), 'MYSQL_ROOT_PASSWORD=' + secret(),
  'JWT_SECRET=' + secret(), 'DEMO_ENABLED=true',
  'DEMO_USER_PASSWORD=' + secret().slice(0, 16),
  'DEMO_ADMIN_PASSWORD=' + secret().slice(0, 16)
]
try {
  writeFileSync(new URL('../.env', import.meta.url), settings.join('\n') + '\n',
    { flag: 'wx', mode: 0o600 })
  console.log('已创建 .env。开发账号 driver 和 admin 的密码见文件末尾，请勿提交。')
} catch (error) {
  if (error.code !== 'EEXIST') throw error
  console.log('.env 已存在，原内容保持不变。')
}
