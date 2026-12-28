import { defineStore } from 'pinia'
import { ref } from 'vue'
import { useRouter } from 'vue-router'
import * as api from '../api/session'
import { setSession } from '../api/client'

export const useSession = defineStore('session', () => {
  const user = ref<api.User>()
  const router = useRouter()
  let timer: number | undefined

  function clear(expired: boolean) {
    window.clearTimeout(timer)
    setSession('', () => {})
    user.value = undefined
    void router.replace({ name: 'login', query: expired ? { expired: '1' } : {} })
  }

  async function signIn(username: string, password: string) {
    const session = await api.login(username, password)
    const expire = () => clear(true)
    setSession(session.accessToken, expire)
    user.value = session.user
    timer = window.setTimeout(expire, Math.max(0, Date.parse(session.expiresAt) - Date.now()))
    await router.replace(user.value.role === 'ADMIN' ? '/admin' : '/portal')
  }

  async function signOut() {
    await api.logout()
    clear(false)
  }

  function setUser(value: api.User) {
    user.value = value
  }

  return { user, signIn, signOut, setUser }
})
