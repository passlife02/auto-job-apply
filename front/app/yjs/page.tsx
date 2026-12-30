'use client'

import { useState, useEffect } from 'react'
import { createSSEWithBackoff } from '@/lib/sse'
import { BiLogOut, BiSave, BiBriefcase, BiPlay, BiStop } from 'react-icons/bi'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import PageHeader from '@/app/components/PageHeader'
import { API_BASE } from '@/lib/api'

interface YjsConfig {
  id?: number
  keywords?: string
  city?: string
  degree?: string
  jobterm?: string
  workYear?: string
  salary?: string
  cotype?: string
  cosize?: string
}

interface Option { name: string; code: string }
interface YjsOptions { city: Option[]; degree?: Option[]; jobterm?: Option[]; workYear?: Option[]; salary?: Option[]; cotype?: Option[]; cosize?: Option[] }

export default function YjsPage() {
  const [isLoggedIn, setIsLoggedIn] = useState(false)
  const [isDelivering, setIsDelivering] = useState(false)
  const [checkingLogin, setCheckingLogin] = useState(true)
  const [showLogoutDialog, setShowLogoutDialog] = useState(false)
  const [showSaveDialog, setShowSaveDialog] = useState(false)
  const [saveResult, setSaveResult] = useState<{ success: boolean; message: string } | null>(null)
  const [showLogoutResultDialog, setShowLogoutResultDialog] = useState(false)
  const [logoutResult, setLogoutResult] = useState<{ success: boolean; message: string } | null>(null)
  const [backendAvailable, setBackendAvailable] = useState(true)

  const [config, setConfig] = useState<YjsConfig>({ keywords: '', city: '全国', degree: '', jobterm: '', workYear: '', salary: '', cotype: '', cosize: '' })
  const [options, setOptions] = useState<YjsOptions>({ city: [], degree: [], jobterm: [], workYear: [], salary: [], cotype: [], cosize: [] })
  const [loadingConfig, setLoadingConfig] = useState(true)

  useEffect(() => {
    if (typeof window === 'undefined' || typeof EventSource === 'undefined') {
      console.warn('[应届生] EventSource 不可用，无法连接SSE')
      setCheckingLogin(false)
      return
    }

    const client = createSSEWithBackoff(`${API_BASE}/api/jobs/login-status/stream`, {
      onOpen: () => console.log('[应届生 SSE] 连接已打开'),
      onError: (e, attempt, delay) => {
        console.warn(`[应届生 SSE] 连接错误，第${attempt}次重连，延迟 ${delay}ms`, e)
        setCheckingLogin(false)
      },
      listeners: [
        {
          name: 'connected',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              setIsLoggedIn(data.yjsLoggedIn || false)
              setCheckingLogin(false)
            } catch (error) {
              console.error('[应届生 SSE] 解析连接消息失败:', error)
            }
          },
        },
        {
          name: 'login-status',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              if (data.platform === 'yjs') {
                setIsLoggedIn(data.isLoggedIn)
                setCheckingLogin(false)
              }
            } catch (error) {
              console.error('[应届生 SSE] 解析登录状态消息失败:', error)
            }
          },
        },
        { name: 'ping', handler: () => {} },
      ],
    })

    return () => client.close()
  }, [])

  const parseKeywordsFromDb = (raw?: string): string => {
    if (!raw) return ''
    const t = raw.trim()
    if (t.startsWith('[') && t.endsWith(']')) {
      try {
        const arr = JSON.parse(t)
        if (Array.isArray(arr)) return arr.filter(Boolean).join(', ')
      } catch (e) {
        console.warn('[应届生] 解析关键词JSON失败，使用原值:', e)
      }
    }
    return t.replace(/，/g, ',')
  }

  const serializeKeywordsForDb = (display?: string): string => {
    const raw = (display || '').trim()
    if (!raw) return '[]'
    const norm = raw.replace(/，/g, ',')
    const tokens = norm.split(',').map((s) => s.trim()).filter((s) => s.length > 0)
    return JSON.stringify(tokens)
  }

  const fetchAllData = async () => {
    try {
      const res = await fetch(`${API_BASE}/api/yjs/config`)
      const data = await res.json()
      if (data.config) {
        const normalized = { ...data.config }
        normalized.keywords = parseKeywordsFromDb(data.config.keywords)
        setConfig(normalized)
      }
      if (data.options) setOptions(data.options)
    } catch (e) {
      console.error('[应届生] 获取配置失败:', e)
    } finally {
      setLoadingConfig(false)
    }
  }

  useEffect(() => { fetchAllData() }, [])

  useEffect(() => {
    (async () => {
      try {
        const res = await fetch(`${API_BASE}/api/yjs/config`, { method: 'GET' })
        const ok = !!res && res.ok
        setBackendAvailable(ok)
        if (ok) {
          await fetchAllData()
        } else {
          setLoadingConfig(false)
        }
      } catch (e) {
        setBackendAvailable(false)
        setLoadingConfig(false)
      }
    })()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const handleStartDelivery = async () => {
    try {
      setIsDelivering(true)
      const response = await fetch(`${API_BASE}/api/yjs/start`, { method: 'POST' })
      const data = await response.json()
      if (!data.success) setIsDelivering(false)
    } catch (error) {
      setIsDelivering(false)
    }
  }

  const handleStopDelivery = async () => {
    try {
      const response = await fetch(`${API_BASE}/api/yjs/stop`, { method: 'POST' })
      const data = await response.json()
      if (data.success) setIsDelivering(false)
    } catch (error) {}
  }

  const triggerLogout = async () => {
    try {
      const response = await fetch(`${API_BASE}/api/yjs/logout`, { method: 'POST' })
      const data = await response.json()
      setIsLoggedIn(false)
      setLogoutResult({ success: data.success, message: data.success ? '已退出登录，Cookie已清空。' : data.message })
      setShowLogoutResultDialog(true)
    } catch (error) {
      setLogoutResult({ success: false, message: '退出登录失败：网络或服务异常。' })
      setShowLogoutResultDialog(true)
    }
  }

  const handleSaveConfig = async () => {
    try {
      const payload = { ...config, keywords: serializeKeywordsForDb(config.keywords) }
      const response = await fetch(`${API_BASE}/api/yjs/config`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      if (response.ok) {
        try { await fetch(`${API_BASE}/api/cookie/save?platform=yjs`, { method: 'POST' }) } catch {}
        await fetchAllData()
        setSaveResult({ success: true, message: '保存成功，配置已更新。' })
      } else {
        setSaveResult({ success: false, message: '保存失败：后端返回异常状态。' })
      }
      setShowSaveDialog(true)
    } catch (error) {
      console.error('[应届生] 保存配置失败:', error)
      setSaveResult({ success: false, message: '保存失败：网络或服务异常。' })
      setShowSaveDialog(true)
    }
  }

  return (
    <div className="space-y-6">
      <PageHeader
        icon={<BiBriefcase className="text-2xl" />}
        title="应届生求职网配置"
        subtitle="配置应届生求职网平台的求职参数"
        iconClass="text-white"
        accentBgClass="bg-green-600"
        actions={
          <div className="flex items-center gap-2">
            {checkingLogin ? (
              <Button size="sm" disabled className="rounded-full bg-gray-300 text-gray-600 cursor-not-allowed px-4 shadow">
                <BiPlay className="mr-1" /> 检查登录中...
              </Button>
            ) : !isLoggedIn ? (
              <Button size="sm" disabled className="rounded-full bg-gray-300 text-gray-600 cursor-not-allowed px-4 shadow">
                <BiPlay className="mr-1" /> 请先登录应届生求职网
              </Button>
            ) : isDelivering ? (
              <Button onClick={handleStopDelivery} size="sm" className="rounded-full bg-gradient-to-r from-red-500 to-rose-600 hover:from-red-600 hover:to-rose-700 text-white px-4 shadow-lg hover:shadow-xl transition-all duration-300 hover:scale-105">
                <BiStop className="mr-1" /> 停止投递
              </Button>
            ) : (
              <Button onClick={handleStartDelivery} size="sm" className="rounded-full bg-gradient-to-r from-teal-500 to-green-500 hover:from-teal-600 hover:to-green-600 text-white px-4 shadow-lg hover:shadow-xl transition-all duration-300 hover:scale-105">
                <BiPlay className="mr-1" /> 开始投递
              </Button>
            )}
            <Button onClick={() => setShowLogoutDialog(true)} size="sm" className="rounded-full bg-gradient-to-r from-red-500 to-pink-500 hover:from-red-600 hover:to-pink-600 text-white px-4 shadow-lg hover:shadow-xl transition-all duration-300 hover:scale-105">
              <BiLogOut className="mr-1" /> 退出登录
            </Button>
            <Button onClick={handleSaveConfig} size="sm" className="rounded-full bg-gradient-to-r from-blue-500 to-indigo-500 hover:from-blue-600 hover:to-indigo-600 text-white px-4 shadow-lg hover:shadow-xl transition-all duration-300 hover:scale-105">
              <BiSave className="mr-1" /> 保存配置
            </Button>
          </div>
        }
      />

      {!backendAvailable && (
        <Card>
          <CardContent className="pt-6">
            <p className="text-sm text-red-500">后端服务不可用，请检查服务是否启动。</p>
          </CardContent>
        </Card>
      )}

      <Card className="animate-in fade-in slide-in-from-bottom-5 duration-700">
        <CardHeader>
          <CardTitle className="flex items-center gap-2">
            <BiBriefcase className="text-primary" />
            应届生求职网平台说明
          </CardTitle>
        </CardHeader>
        <CardContent>
          <div className="space-y-4">
            <p className="text-sm text-muted-foreground">请在浏览器标签页中登录应届生求职网（q.yingjiesheng.com），登录成功后系统会自动检测登录状态。</p>
            <p className="text-sm text-muted-foreground">若触发访问验证（滑块），请在浏览器中手动拖动滑块完成验证。</p>
            <p className="text-sm text-muted-foreground">登录成功后，点击“开始投递”按钮启动自动投递任务。</p>
            <p className="text-sm text-muted-foreground">点击“保存配置”按钮可手动保存当前登录相关信息到数据库。</p>
          </div>
        </CardContent>
      </Card>

      <Card className="animate-in fade-in slide-in-from-bottom-5 duration-700">
        <CardHeader>
          <CardTitle className="flex items-center gap-2">
            <BiBriefcase className="text-primary" />
            配置参数
          </CardTitle>
        </CardHeader>
        <CardContent>
          {loadingConfig ? (
            <p className="text-sm text-muted-foreground">配置加载中...</p>
          ) : (
            <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
              <div className="space-y-2">
                <Label>搜索关键词（逗号分隔）</Label>
                <Input
                  placeholder="如：运维, 网络, 实施"
                  value={config.keywords || ''}
                  onChange={(e) => setConfig((c) => ({ ...c, keywords: e.target.value }))}
                />
              </div>
              <div className="space-y-2">
                <Label>工作城市</Label>
                <Select
                  value={config.city || '全国'}
                  onChange={(e) => setConfig((c) => ({ ...c, city: e.target.value }))}
                >
                  {(options.city || []).map((o) => (
                    <option key={o.code} value={o.name}>{o.name}</option>
                  ))}
                </Select>
              </div>
              <div className="space-y-2">
                <Label>学历要求</Label>
                <Select
                  value={config.degree || ''}
                  onChange={(e) => setConfig((c) => ({ ...c, degree: e.target.value }))}
                >
                  {(options.degree || []).map((o) => (
                    <option key={o.code || 'all'} value={o.code}>{o.name}</option>
                  ))}
                </Select>
              </div>
              <div className="space-y-2">
                <Label>职位类型</Label>
                <Select
                  value={config.jobterm || ''}
                  onChange={(e) => setConfig((c) => ({ ...c, jobterm: e.target.value }))}
                >
                  {(options.jobterm || []).map((o) => (
                    <option key={o.code || 'all'} value={o.code}>{o.name}</option>
                  ))}
                </Select>
              </div>
              <div className="space-y-2">
                <Label>工作年限</Label>
                <Select
                  value={config.workYear || ''}
                  onChange={(e) => setConfig((c) => ({ ...c, workYear: e.target.value }))}
                >
                  {(options.workYear || []).map((o) => (
                    <option key={o.code || 'all'} value={o.code}>{o.name}</option>
                  ))}
                </Select>
              </div>
              <div className="space-y-2">
                <Label>薪资范围</Label>
                <Select
                  value={config.salary || ''}
                  onChange={(e) => setConfig((c) => ({ ...c, salary: e.target.value }))}
                >
                  {(options.salary || []).map((o) => (
                    <option key={o.code || 'all'} value={o.code}>{o.name}</option>
                  ))}
                </Select>
              </div>
              <div className="space-y-2">
                <Label>公司性质</Label>
                <Select
                  value={config.cotype || ''}
                  onChange={(e) => setConfig((c) => ({ ...c, cotype: e.target.value }))}
                >
                  {(options.cotype || []).map((o) => (
                    <option key={o.code || 'all'} value={o.code}>{o.name}</option>
                  ))}
                </Select>
              </div>
              <div className="space-y-2">
                <Label>公司规模</Label>
                <Select
                  value={config.cosize || ''}
                  onChange={(e) => setConfig((c) => ({ ...c, cosize: e.target.value }))}
                >
                  {(options.cosize || []).map((o) => (
                    <option key={o.code || 'all'} value={o.code}>{o.name}</option>
                  ))}
                </Select>
              </div>
            </div>
          )}
        </CardContent>
      </Card>

      {showLogoutDialog && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/40">
          <Card className="bg-white dark:bg-neutral-900 rounded-2xl shadow-2xl w-[92%] max-w-sm border-0">
            <CardHeader className="pb-2">
              <CardTitle className="text-lg flex items-center gap-2">
                <BiLogOut className="text-red-500" /> 确认退出登录
              </CardTitle>
            </CardHeader>
            <CardContent>
              <p className="text-sm text-muted-foreground mb-4">退出后将清除Cookie并切换为未登录状态。</p>
              <div className="flex justify-end gap-2">
                <Button variant="ghost" onClick={() => setShowLogoutDialog(false)} className="rounded-full px-4">取消</Button>
                <Button onClick={async () => { await triggerLogout(); setShowLogoutDialog(false) }} className="rounded-full bg-gradient-to-r from-red-500 to-rose-600 text-white px-4">确认退出</Button>
              </div>
            </CardContent>
          </Card>
        </div>
      )}

      {showLogoutResultDialog && logoutResult && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/30">
          <Card className="bg-white dark:bg-neutral-900 rounded-2xl shadow-2xl w-[92%] max-w-sm border-0">
            <CardHeader className="pb-2">
              <CardTitle className="text-lg flex items-center gap-2">
                <BiLogOut className={logoutResult.success ? 'text-green-500' : 'text-red-500'} />
                {logoutResult.success ? '退出登录成功' : '退出登录失败'}
              </CardTitle>
            </CardHeader>
            <CardContent>
              <p className="text-sm text-muted-foreground mb-4">{logoutResult.message}</p>
              <Button onClick={() => setShowLogoutResultDialog(false)} className={`rounded-full px-4 ${logoutResult.success ? 'bg-green-500' : 'bg-red-500'} text-white`}>知道了</Button>
            </CardContent>
          </Card>
        </div>
      )}

      {showSaveDialog && saveResult && (
        <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/30">
          <Card className="bg-white dark:bg-neutral-900 rounded-2xl shadow-2xl w-[92%] max-w-sm border-0">
            <CardHeader className="pb-2">
              <CardTitle className="text-lg flex items-center gap-2">
                <BiSave className={saveResult.success ? 'text-green-500' : 'text-red-500'} />
                {saveResult.success ? '保存成功' : '保存失败'}
              </CardTitle>
            </CardHeader>
            <CardContent>
              <p className="text-sm text-muted-foreground mb-4">{saveResult.message}</p>
              <Button onClick={() => setShowSaveDialog(false)} className={`rounded-full px-4 ${saveResult.success ? 'bg-green-500' : 'bg-red-500'} text-white`}>知道了</Button>
            </CardContent>
          </Card>
        </div>
      )}
    </div>
  )
}
