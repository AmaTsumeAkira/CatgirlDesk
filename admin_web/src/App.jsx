import React, { useEffect, useState, useCallback } from 'react';
import {
  Layout,
  Menu,
  Card,
  Row,
  Col,
  Statistic,
  Button,
  Space,
  Input,
  InputNumber,
  Select,
  Switch,
  Form,
  Tabs,
  Tag,
  Typography,
  message,
  Divider,
  Popconfirm,
} from 'antd';
import {
  DashboardOutlined,
  SettingOutlined,
  CalendarOutlined,
  FileTextOutlined,
  PlusOutlined,
  DeleteOutlined,
  SaveOutlined,
  SendOutlined,
  EyeOutlined,
  MoonOutlined,
  SunOutlined,
  DesktopOutlined,
  ReloadOutlined,
  SearchOutlined,
  CameraOutlined,
  BellOutlined,
  ThunderboltOutlined,
  UploadOutlined,
  RollbackOutlined,
  BookOutlined,
} from '@ant-design/icons';

const { Sider, Header, Content } = Layout;
const { Title, Text } = Typography;

export default function App() {
  const [menuKey, setMenuKey] = useState('overview');
  const [collapsed, setCollapsed] = useState(false);
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);

  const [cfg, setCfg] = useState({});
  const [status, setStatus] = useState({});
  const [device, setDevice] = useState({});
  const [presence, setPresence] = useState({});
  const [memory, setMemory] = useState({ files: [], contents: {}, today: '' });
  const [activeMemFile, setActiveMemFile] = useState('SOUL.md');
  const [memDraft, setMemDraft] = useState('');

  // Form states
  const [dsKey, setDsKey] = useState('');
  const [mmKey, setMmKey] = useState('');
  const [dsModel, setDsModel] = useState('deepseek-flash');
  const [defaultVoice, setDefaultVoice] = useState('ds_stella');
  const [thinkingEnabled, setThinkingEnabled] = useState(false);
  const [reasoningEffort, setReasoningEffort] = useState('low');
  const [bgTheme, setBgTheme] = useState('auto');
  const [cityName, setCityName] = useState('北京');
  const [cityLat, setCityLat] = useState(37.7953);
  const [cityLon, setCityLon] = useState(112.567);
  const [geoQuery, setGeoQuery] = useState('');
  const [geoList, setGeoList] = useState([]);
  const [countdowns, setCountdowns] = useState([]);
  const [presEnabled, setPresEnabled] = useState(true);
  const [presInterval, setPresInterval] = useState(5);
  const [presMisses, setPresMisses] = useState(2);
  const [smartCareEnabled, setSmartCareEnabled] = useState(true);
  const [sitCareMinutes, setSitCareMinutes] = useState(90);
  const [returnGreetEnabled, setReturnGreetEnabled] = useState(true);
  const [returnGreetAwayMin, setReturnGreetAwayMin] = useState(30);

  // Persistent reminders, memory distillation, LAN hot-update, Speaker ID, GPS & Weather FX
  const [reminders, setReminders] = useState([]);
  const [remMins, setRemMins] = useState(30);
  const [remMsg, setRemMsg] = useState('');
  const [distilling, setDistilling] = useState(false);
  const [hotFiles, setHotFiles] = useState([]);
  const [hotPath, setHotPath] = useState('static/index.html');
  const [hotUploading, setHotUploading] = useState(false);
  const [speakersInfo, setSpeakersInfo] = useState({ speakers: [], enrolling: '', strict_mode: false, threshold: 0.56, last_speaker: '', last_score: 0 });
  const [enrollName, setEnrollName] = useState('主人');
  const [speakerStrict, setSpeakerStrict] = useState(false);
  const [speakerThreshold, setSpeakerThreshold] = useState(0.56);
  const [facesInfo, setFacesInfo] = useState({ faces: [], threshold: 0.38, last_name: '', last_score: 0 });
  const [faceEnrollName, setFaceEnrollName] = useState('主人');
  const [faceThreshold, setFaceThreshold] = useState(0.38);
  const [faceBusy, setFaceBusy] = useState(false);
  const [weatherFxMode, setWeatherFxMode] = useState('auto');
  const [gpsInfo, setGpsInfo] = useState({});
  const [notesData, setNotesData] = useState({ files: [], contents: {} });
  const [activeNote, setActiveNote] = useState('');
  const [noteDraft, setNoteDraft] = useState('');
  const [newNoteName, setNewNoteName] = useState('');
  const [noteSearchQ, setNoteSearchQ] = useState('');
  const [noteHits, setNoteHits] = useState([]);
  const [sensorsCfg, setSensorsCfg] = useState({
    double_tap_enabled: true,
    double_tap_sensitivity: 'medium',
    air_wave_enabled: true,
    face_down_sleep_enabled: true,
    gyro_parallax_enabled: true,
  });
  const [logsList, setLogsList] = useState([]);
  const [logCat, setLogCat] = useState('all');
  const [backupBusy, setBackupBusy] = useState(false);

  // Remote chat & live screenshot (in-memory only, not saved)
  const [chatInput, setChatInput] = useState('');
  const [chatSending, setChatSending] = useState(false);
  const [chatReply, setChatReply] = useState('');
  const [shotUrl, setShotUrl] = useState('');
  const [shotLoading, setShotLoading] = useState(false);
  const [shotTime, setShotTime] = useState('');

  const loadAll = useCallback(async (silent = false) => {
    if (!silent) setLoading(true);
    try {
      const [c, s, d, p, m, remRes, hotRes, spkRes, faceRes, noteRes] = await Promise.all([
        fetch('/api/config').then((r) => r.json()),
        fetch('/api/status').then((r) => r.json()),
        fetch('/api/device_info').then((r) => r.json()),
        fetch('/api/presence_status').then((r) => r.json()),
        fetch('/api/memory').then((r) => r.json()),
        fetch('/api/reminders').then((r) => r.json()).catch(() => ({ reminders: [] })),
        fetch('/api/hotupdate/list').then((r) => r.json()).catch(() => ({ files: [] })),
        fetch('/api/speakers').then((r) => r.json()).catch(() => ({ speakers: [] })),
        fetch('/api/faces').then((r) => r.json()).catch(() => ({ faces: [] })),
        fetch('/api/notes').then((r) => r.json()).catch(() => ({ files: [], contents: {} })),
      ]);
      setCfg(c);
      setStatus(s);
      setDevice(d);
      setPresence(p);
      setMemory(m);
      setReminders(remRes.reminders || []);
      setHotFiles(hotRes.files || []);
      setSpeakersInfo(spkRes || { speakers: [] });
      setFacesInfo(faceRes || { faces: [] });
      setNotesData(noteRes || { files: [], contents: {} });
      if (!activeNote && noteRes && noteRes.files && noteRes.files.length > 0) {
        const first = noteRes.files[0].name;
        setActiveNote(first);
        setNoteDraft((noteRes.contents && noteRes.contents[first]) || '');
      }
      setSpeakerStrict(!!c.speaker_strict_mode);
      setSpeakerThreshold(c.speaker_threshold ?? 0.56);
      setFaceThreshold(c.face_threshold ?? 0.38);
      setWeatherFxMode(c.weather_fx_mode || s.weather_fx_mode || 'auto');
      setGpsInfo(c.gps || s.gps || {});
      if (c.sensors || s.sensors) {
        setSensorsCfg((prev) => ({ ...prev, ...(c.sensors || s.sensors) }));
      }
      fetch('/api/logs').then((r) => r.json()).then((res) => setLogsList(res.logs || [])).catch(() => {});

      setDsModel(c.deepseek_model || 'deepseek-flash');
      setDefaultVoice(c.default_voice || s.voice || 'ds_stella');
      setThinkingEnabled(!!c.thinking_enabled);
      setReasoningEffort(c.reasoning_effort || 'low');
      setBgTheme(c.background || s.background || 'auto');
      const fb = c.city_fallback || { name: '北京', lat: 39.9042, lon: 116.4074 };
      setCityName(fb.name || '北京');
      setCityLat(fb.lat ?? 37.7953);
      setCityLon(fb.lon ?? 112.567);
      setCountdowns(c.countdowns || []);
      setPresEnabled(c.presence_enabled !== false);
      setPresInterval(c.presence_interval_min || p.interval_minutes || 5);
      setPresMisses(c.presence_misses_to_sleep || p.misses_to_sleep || 2);
      setSmartCareEnabled(c.smart_care_enabled !== false);
      setSitCareMinutes(c.sit_care_minutes ?? 90);
      setReturnGreetEnabled(c.return_greet_enabled !== false);
      setReturnGreetAwayMin(c.return_greet_away_min ?? 30);

      setMemDraft((prev) => (prev ? prev : (m.contents && m.contents[activeMemFile]) || ''));
    } catch (e) {
      if (!silent) message.error('读取设备状态失败：' + e.message);
    } finally {
      if (!silent) setLoading(false);
    }
  }, [activeMemFile]);

  useEffect(() => {
    loadAll();
    const timer = setInterval(() => {
      Promise.all([
        fetch('/api/device_info').then((r) => r.json()),
        fetch('/api/presence_status').then((r) => r.json()),
      ])
        .then(([d, p]) => {
          setDevice(d);
          setPresence(p);
        })
        .catch(() => {});
    }, 8000);
    return () => clearInterval(timer);
  }, [loadAll]);

  const handleSaveConfig = async () => {
    setSaving(true);
    try {
      const cleanCds = countdowns
        .filter((x) => (x.label || '').trim())
        .map((x, idx) => ({
          id: x.id || `cd_${idx}`,
          label: x.label.trim(),
          month: Math.max(1, Math.min(12, Number(x.month) || 1)),
          day: Math.max(1, Math.min(31, Number(x.day) || 1)),
        }));
      const payload = {
        deepseek_model: dsModel.trim() || 'deepseek-flash',
        default_voice: defaultVoice,
        thinking_enabled: thinkingEnabled,
        reasoning_effort: reasoningEffort,
        city_fallback: {
          name: cityName.trim() || '北京',
          lat: Number(cityLat) || 37.7953,
          lon: Number(cityLon) || 112.567,
        },
        countdowns: cleanCds,
        presence_enabled: presEnabled,
        presence_interval_min: Math.max(1, Math.min(60, Number(presInterval) || 5)),
        presence_misses_to_sleep: Math.max(1, Math.min(10, Number(presMisses) || 2)),
        smart_care_enabled: smartCareEnabled,
        sit_care_minutes: Math.max(0, Math.min(360, Number(sitCareMinutes) || 0)),
        return_greet_enabled: returnGreetEnabled,
        return_greet_away_min: Math.max(5, Math.min(240, Number(returnGreetAwayMin) || 30)),
        speaker_strict_mode: speakerStrict,
        speaker_threshold: Math.max(0.35, Math.min(0.85, Number(speakerThreshold) || 0.56)),
        face_threshold: Math.max(0.25, Math.min(0.75, Number(faceThreshold) || 0.38)),
        weather_fx_mode: weatherFxMode,
      };
      if (dsKey.trim()) payload.deepseek_api_key = dsKey.trim();
      if (mmKey.trim()) payload.mimo_api_key = mmKey.trim();

      const res = await fetch('/api/config', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      }).then((r) => r.json());

      if (res.ok) {
        setDsKey('');
        setMmKey('');
        message.success('配置已保存并实时生效');
        setTimeout(() => loadAll(true), 600);
      } else {
        message.error('保存失败');
      }
    } catch (e) {
      message.error('保存出错：' + e.message);
    } finally {
      setSaving(false);
    }
  };

  const handleGeoSearch = async (q) => {
    const kw = (q || geoQuery).trim();
    if (!kw) return;
    try {
      const data = await fetch('/api/geo?q=' + encodeURIComponent(kw)).then((r) => r.json());
      const list = data.results || [];
      setGeoList(list);
      if (!list.length) message.warning('未找到匹配城市');
    } catch {
      message.error('城市定位失败');
    }
  };

  const handleScreen = async (action) => {
    try {
      await fetch('/api/screen', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ action }),
      });
      message.success(action === 'sleep' ? '已发送熄屏指令（30秒内切断屏幕供电）' : '已唤醒亮屏');
      setTimeout(() => loadAll(true), 500);
    } catch {
      message.error('屏幕控制失败');
    }
  };

  const handleBgSwitch = async (bg) => {
    setBgTheme(bg);
    try {
      await fetch('/api/config', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ background: bg }),
      });
      message.success('背景已切换并实时生效');
    } catch {
      message.error('切换背景失败');
    }
  };

  const handleCaptureScreen = async () => {
    setShotLoading(true);
    try {
      const resp = await fetch('/api/screenshot?t=' + Date.now(), { cache: 'no-store' });
      if (!resp.ok) throw new Error('HTTP ' + resp.status);
      const blob = await resp.blob();
      if (shotUrl) URL.revokeObjectURL(shotUrl);
      setShotUrl(URL.createObjectURL(blob));
      setShotTime(new Date().toLocaleTimeString());
    } catch (e) {
      message.error('截屏失败（请确认手机处于亮屏状态）');
    } finally {
      setShotLoading(false);
    }
  };

  const handleFaceCheck = async () => {
    message.loading({ content: '正在调用前摄检测人脸…', key: 'face' });
    try {
      const r = await fetch('/api/presence_check', { method: 'POST' }).then((x) => x.json());
      setPresence(r);
      message.success({
        content: `检测完成：识别到 ${r.last_face_count} 张人脸（连续无人 ${r.consecutive_misses}/${r.misses_to_sleep}）`,
        key: 'face',
      });
    } catch {
      message.error({ content: '人脸检测失败', key: 'face' });
    }
  };

  const handleRemoteChat = async () => {
    const text = chatInput.trim();
    if (!text) return;
    setChatSending(true);
    setChatInput('');
    setChatReply('小鱼思考并播报中…');
    try {
      const r = await fetch('/api/chat', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ text }),
      }).then((x) => x.json());
      setChatReply(r.reply || '(无回复)');
    } catch (e) {
      setChatReply('发送失败：' + e.message);
    } finally {
      setChatSending(false);
    }
  };

  const handleSaveMemory = async () => {
    try {
      const r = await fetch('/api/memory', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ file: activeMemFile, content: memDraft }),
      }).then((x) => x.json());
      if (r.ok) {
        setMemory((prev) => ({
          ...prev,
          contents: { ...prev.contents, [activeMemFile]: memDraft },
        }));
        message.success(`已保存 ${activeMemFile}`);
      } else {
        message.error('保存失败');
      }
    } catch {
      message.error('保存失败');
    }
  };

  const handleAddReminder = async () => {
    const msg = remMsg.trim();
    if (!msg) return message.warning('请输入提醒内容');
    try {
      const r = await fetch('/api/reminders', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ minutes: Number(remMins) || 30, message: msg }),
      }).then((x) => x.json());
      if (r.ok) {
        setRemMsg('');
        setReminders(r.reminders || []);
        message.success('已添加持久化提醒');
      }
    } catch {
      message.error('添加提醒失败');
    }
  };

  const handleDeleteReminder = async (id) => {
    try {
      await fetch('/api/reminders/delete', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ id }),
      });
      setReminders((prev) => prev.filter((x) => x.id !== id));
      message.success('已删除提醒');
    } catch {
      message.error('删除失败');
    }
  };

  const handleDistillMemory = async () => {
    setDistilling(true);
    try {
      const r = await fetch('/api/memory/distill', { method: 'POST' }).then((x) => x.json());
      if (r.ok && r.added) {
        message.success(`已沉淀今日记忆到 ${r.file}`);
        const m = await fetch('/api/memory').then((x) => x.json());
        setMemory(m);
        setActiveMemFile(r.file);
        setMemDraft((m.contents && m.contents[r.file]) || '');
      } else if (r.ok) {
        message.info(r.message || '暂无新增长期记忆');
      } else {
        message.warning(r.message || '提炼失败');
      }
    } catch (e) {
      message.error('提炼出错：' + e.message);
    } finally {
      setDistilling(false);
    }
  };

  const handleHotUploadFile = async (e) => {
    const file = e.target.files && e.target.files[0];
    e.target.value = '';
    if (!file) return;
    const targetPath = (hotPath || '').trim() || `static/${file.name}`;
    setHotUploading(true);
    try {
      const b64 = await new Promise((resolve, reject) => {
        const reader = new FileReader();
        reader.onload = () => resolve(String(reader.result || ''));
        reader.onerror = reject;
        reader.readAsDataURL(file);
      });
      const r = await fetch('/api/hotupdate/upload', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ path: targetPath, base64: b64, reload_ui: true }),
      }).then((x) => x.json());
      if (r.ok) {
        message.success(`已热更新 ${r.path}（${(r.size / 1024).toFixed(1)} KB），桌面已自动刷新`);
        const list = await fetch('/api/hotupdate/list').then((x) => x.json());
        setHotFiles(list.files || []);
      } else {
        message.error(r.error || '上传失败');
      }
    } catch (err) {
      message.error('热更新失败：' + err.message);
    } finally {
      setHotUploading(false);
    }
  };

  const handleHotReset = async (path = '') => {
    try {
      await fetch('/api/hotupdate/reset', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(path ? { path } : {}),
      });
      const list = await fetch('/api/hotupdate/list').then((x) => x.json());
      setHotFiles(list.files || []);
      message.success(path ? `已还原 ${path}` : '已还原全部前端文件为 APK 内置版');
    } catch {
      message.error('还原失败');
    }
  };

  const handleWeatherFxSwitch = async (mode) => {
    setWeatherFxMode(mode);
    try {
      await fetch('/api/config', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ weather_fx_mode: mode }),
      });
      message.success('天气粒子特效已切换');
    } catch {
      message.error('切换失败');
    }
  };

  const handleStartEnroll = async () => {
    const nm = enrollName.trim() || '主人';
    try {
      await fetch('/api/speakers/enroll_start', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ name: nm }),
      });
      message.info(`已开启声纹录入：请对着设备正常说一句 2~4 秒的话（录入「${nm}」）`, 5);
      setTimeout(() => loadAll(true), 500);
    } catch {
      message.error('启动录入失败');
    }
  };

  const handleCancelEnroll = async () => {
    await fetch('/api/speakers/enroll_cancel', { method: 'POST' }).catch(() => {});
    loadAll(true);
  };

  const handleDeleteSpeaker = async (name) => {
    await fetch('/api/speakers/delete', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name }),
    }).catch(() => {});
    message.success(`已删除声纹：${name}`);
    loadAll(true);
  };

  const handleEnrollFace = async () => {
    const nm = faceEnrollName.trim() || '主人';
    setFaceBusy(true);
    message.loading({ content: `请面向设备前摄，正在自动抓拍 3 帧录入「${nm}」人脸…`, key: 'faceid', duration: 0 });
    try {
      const r = await fetch('/api/faces/enroll', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ name: nm, samples: 3 }),
      }).then((x) => x.json());
      if (r.ok) {
        message.success({ content: `已录入「${r.name}」人脸（新增 ${r.added} 帧，共 ${r.total} 帧）`, key: 'faceid' });
        loadAll(true);
      } else {
        message.warning({ content: r.error || '未检测到清晰正脸', key: 'faceid' });
      }
    } catch (e) {
      message.error({ content: '人脸录入出错：' + e.message, key: 'faceid' });
    } finally {
      setFaceBusy(false);
    }
  };

  const handleIdentifyFace = async () => {
    setFaceBusy(true);
    message.loading({ content: '正在调用本地 SFace 识别当前桌前人脸…', key: 'faceid', duration: 0 });
    try {
      const r = await fetch('/api/faces/identify', { method: 'POST' }).then((x) => x.json());
      if (r.ok) {
        message.success({ content: `识别结果：${r.name}（相似度 ${r.score}）`, key: 'faceid' });
        loadAll(true);
      } else {
        message.warning({ content: r.error || '未检测到人脸', key: 'faceid' });
      }
    } catch (e) {
      message.error({ content: '识别出错：' + e.message, key: 'faceid' });
    } finally {
      setFaceBusy(false);
    }
  };

  const handleDeleteFace = async (name) => {
    await fetch('/api/faces/delete', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name }),
    }).catch(() => {});
    message.success(`已删除人脸：${name}`);
    loadAll(true);
  };

  const handleGpsRefresh = async () => {
    try {
      const g = await fetch('/api/gps/refresh', { method: 'POST' }).then((r) => r.json());
      setGpsInfo(g);
      message.success(g.ok ? `GPS 已更新：${g.city || ''} (${g.lat}, ${g.lon})` : '已触发 GPS 定位搜索，请稍候刷新');
      setTimeout(() => loadAll(true), 1500);
    } catch {
      message.error('GPS 刷新失败');
    }
  };

  const batt = device.battery || status.battery || {};
  const bal = status.balance || {};
  const weather = status.weather || {};
  const tStats = status.token_stats || {};

  const handleSaveSensors = async (nextCfg) => {
    const payload = nextCfg || sensorsCfg;
    setSensorsCfg(payload);
    try {
      const r = await fetch('/api/config', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ sensors: payload }),
      }).then((x) => x.json());
      if (r.ok) message.success('硬件传感器与 3D 视差配置已实时生效');
    } catch (e) {
      message.error('保存失败：' + e.message);
    }
  };

  const handleExportBackup = async () => {
    setBackupBusy(true);
    try {
      const data = await fetch('/api/backup/export').then((r) => r.json());
      if (!data.ok) {
        message.error('导出失败：' + (data.error || '未知错误'));
        return;
      }
      const blob = new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      const dt = new Date().toISOString().slice(0, 10).replace(/-/g, '');
      a.download = `catgirldesk-backup-${dt}.json`;
      document.body.appendChild(a);
      a.click();
      a.remove();
      URL.revokeObjectURL(url);
      message.success('已导出完整个人数据备份（含声纹、人脸、记忆与笔记）');
    } catch (e) {
      message.error('导出异常：' + e.message);
    } finally {
      setBackupBusy(false);
    }
  };

  const handleImportBackup = async (file) => {
    if (!file) return;
    setBackupBusy(true);
    try {
      const text = await file.text();
      const r = await fetch('/api/backup/import', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: text,
      }).then((x) => x.json());
      if (r.ok) {
        message.success(`恢复成功，共恢复 ${r.restored} 项数据！`);
        await loadAll(true);
      } else {
        message.error(r.error || '备份文件格式错误');
      }
    } catch (e) {
      message.error('导入异常：' + e.message);
    } finally {
      setBackupBusy(false);
    }
  };

  const loadLogs = async () => {
    try {
      const res = await fetch('/api/logs').then((r) => r.json());
      setLogsList(res.logs || []);
    } catch (e) {}
  };

  const handleClearLogs = async () => {
    await fetch('/api/logs/clear', { method: 'POST' }).catch(() => {});
    setLogsList([]);
    message.success('实时日志已清空');
  };

  const menuItems = [
    { key: 'overview', icon: <DashboardOutlined />, label: '总览与控制' },
    { key: 'basic', icon: <SettingOutlined />, label: '基础与密钥' },
    { key: 'schedule', icon: <CalendarOutlined />, label: '倒计时与护屏' },
    { key: 'notes', icon: <BookOutlined />, label: '个人笔记 RAG' },
    { key: 'memory', icon: <FileTextOutlined />, label: '人设与记忆' },
    { key: 'logs', icon: <ThunderboltOutlined />, label: '传感器·备份·日志' },
  ];

  const memLabelMap = {
    'SOUL.md': '角色人设 (SOUL.md)',
    'USER.md': '主人档案 (USER.md)',
  };

  return (
    <Layout style={{ minHeight: '100vh' }}>
      <Sider
        theme="light"
        collapsible
        collapsed={collapsed}
        onCollapse={setCollapsed}
        width={216}
        style={{
          borderRight: '1px solid #f0f0f0',
          position: 'sticky',
          top: 0,
          height: '100vh',
          overflow: 'hidden',
          alignSelf: 'flex-start',
        }}
      >
        <div
          style={{
            height: 60,
            display: 'flex',
            alignItems: 'center',
            justifyContent: collapsed ? 'center' : 'flex-start',
            padding: collapsed ? 0 : '0 20px',
            gap: 10,
            borderBottom: '1px solid #f0f0f0',
          }}
        >
          <img
            src="/static/assets/ui/deepseek_avatar.webp"
            alt="小鱼"
            style={{ width: 32, height: 32, borderRadius: '50%' }}
          />
          {!collapsed && (
            <Text strong style={{ fontSize: 15, whiteSpace: 'nowrap' }}>
              小鱼桌面后台
            </Text>
          )}
        </div>
        <Menu
          mode="inline"
          selectedKeys={[menuKey]}
          onClick={({ key }) => {
            setMenuKey(key);
            if (key === 'logs') loadLogs();
          }}
          items={menuItems}
          style={{ borderInlineEnd: 0, paddingTop: 8 }}
        />
      </Sider>

      <Layout>
        <Header
          style={{
            background: '#fff',
            padding: '0 24px',
            height: 60,
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            borderBottom: '1px solid #f0f0f0',
          }}
        >
          <Space>
            <Title level={5} style={{ margin: 0 }}>
              {menuItems.find((i) => i.key === menuKey)?.label}
            </Title>
            <Tag color={status.daemon_ready ? 'green' : 'processing'}>
              {status.daemon_ready ? '语音引擎就绪' : '引擎加载中'}
            </Tag>
            {status.solar_term && status.solar_term.current && (
              <Tag color="geekblue">
                {status.solar_term.current} · 距{status.solar_term.next} {status.solar_term.days_to_next}天
              </Tag>
            )}
          </Space>
          <Space>
            <Button icon={<ReloadOutlined />} onClick={() => loadAll()} loading={loading}>
              刷新
            </Button>
            <Button icon={<DesktopOutlined />} href="/" target="_blank">
              桌面预览
            </Button>
          </Space>
        </Header>

        <Content style={{ padding: 24, maxWidth: 1080, width: '100%', margin: '0 auto' }}>
          {menuKey === 'overview' && (
            <Space direction="vertical" size={16} style={{ width: '100%' }}>
              <Row gutter={[16, 16]}>
                <Col xs={24} sm={12} md={6}>
                  <Card size="small">
                    <Statistic
                      title="电池与直供电"
                      value={batt.current_a || '0.00 A'}
                      suffix={<Tag color="green">{batt.status || '--'}</Tag>}
                    />
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      电量 {batt.capacity ?? '--'}% · 温度 {batt.temp_c ?? '--'}°C
                    </Text>
                  </Card>
                </Col>
                <Col xs={24} sm={12} md={6}>
                  <Card size="small">
                    <Statistic
                      title="DeepSeek 余额"
                      value={bal.ok ? `¥${bal.total}` : '--.--'}
                    />
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      {weather.city || '北京'} {weather.temp || '--'} {weather.desc || ''}
                    </Text>
                  </Card>
                </Col>
                <Col xs={24} sm={12} md={6}>
                  <Card size="small">
                    <Statistic
                      title="人脸护屏"
                      value={presence.is_sleeping ? `已熄屏(每${presence.current_interval_minutes || 1}分)` : `每${presence.current_interval_minutes || presence.interval_minutes || 1}分钟`}
                    />
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      上次人脸 {presence.last_face_count ?? -1} · 无人 {presence.consecutive_misses ?? 0}/{presence.misses_to_sleep ?? 2}
                    </Text>
                  </Card>
                </Col>
                <Col xs={24} sm={12} md={6}>
                  <Card size="small">
                    <Statistic title="内存与气压" value={device.ram ? device.ram.split(' ')[0] : '--'} />
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      光感 {device.ambient_lux ?? -1} lux
                      {device.pressure_hpa ? ` · ${device.pressure_hpa} hPa` : ''}
                      {` · ${device.uptime || '--'}`}
                    </Text>
                  </Card>
                </Col>
              </Row>

              <Card title="快捷控制" size="small">
                <Space wrap>
                  <Button type="primary" icon={<CameraOutlined />} loading={shotLoading} onClick={handleCaptureScreen}>
                    截取手机屏幕
                  </Button>
                  <Button icon={<EyeOutlined />} onClick={handleFaceCheck}>
                    立刻人脸检测
                  </Button>
                  <Button icon={<MoonOutlined />} onClick={() => handleScreen('sleep')}>
                    远程熄屏
                  </Button>
                  <Button icon={<SunOutlined />} onClick={() => handleScreen('wake')}>
                    远程亮屏
                  </Button>
                  <Select
                    value={bgTheme}
                    onChange={handleBgSwitch}
                    style={{ width: 156 }}
                    options={[
                      { value: 'auto', label: '背景：自动随节气与昼夜' },
                      { value: 'winter_snow', label: '背景：冬雪暖窗' },
                      { value: 'autumn_maple', label: '背景：金秋落叶窗' },
                      { value: 'daylight', label: '背景：晴日圆窗' },
                      { value: 'twilight', label: '背景：暮色圆窗' },
                      { value: 'sky_garden', label: '背景：天空花园' },
                    ]}
                  />
                  <Select
                    value={weatherFxMode}
                    onChange={handleWeatherFxSwitch}
                    style={{ width: 170 }}
                    options={[
                      { value: 'auto', label: '粒子：跟随节气与天气' },
                      { value: 'petals', label: '节气粒子：樱花春瓣' },
                      { value: 'fireflies', label: '节气粒子：夏夜萤火' },
                      { value: 'leaves', label: '节气粒子：金秋落叶' },
                      { value: 'snow', label: '节气粒子：冬日飘雪' },
                      { value: 'rain', label: '天气粒子：细雨效果' },
                      { value: 'sun', label: '天气粒子：晴日光尘' },
                      { value: 'night', label: '天气粒子：星夜流星' },
                      { value: 'off', label: '天气粒子：关闭' },
                    ]}
                  />
                </Space>
              </Card>

              {shotUrl && (
                <Card
                  title={`手机当前画面（${shotTime} · 仅内存预览不存储）`}
                  size="small"
                  extra={
                    <Space>
                      <Button size="small" icon={<ReloadOutlined />} loading={shotLoading} onClick={handleCaptureScreen}>
                        刷新截图
                      </Button>
                      <Button
                        size="small"
                        onClick={() => {
                          URL.revokeObjectURL(shotUrl);
                          setShotUrl('');
                        }}
                      >
                        关闭
                      </Button>
                    </Space>
                  }
                >
                  <img
                    src={shotUrl}
                    alt="手机实时截屏"
                    style={{
                      width: '100%',
                      maxHeight: 460,
                      objectFit: 'contain',
                      borderRadius: 8,
                      border: '1px solid #f0f0f0',
                      display: 'block',
                      background: '#000',
                    }}
                  />
                </Card>
              )}

              <Card
                title="Token 消耗与 1M 上下文前缀缓存"
                size="small"
                extra={
                  <Popconfirm
                    title="总结当前对话并开启全新会话？"
                    onConfirm={async () => {
                      await fetch('/api/session/compact', { method: 'POST' });
                      message.success('正在总结压缩并开启新会话…');
                      setTimeout(() => loadAll(true), 2500);
                    }}
                  >
                    <Button size="small">压缩并开新会话</Button>
                  </Popconfirm>
                }
              >
                <Row gutter={[16, 12]}>
                  <Col xs={12} sm={6}>
                    <Statistic
                      title="最近一轮缓存命中率"
                      value={tStats.last_cache_hit_pct ?? 0}
                      suffix="%"
                      valueStyle={{ color: (tStats.last_cache_hit_pct ?? 0) >= 60 ? '#3f8600' : '#1677ff' }}
                    />
                  </Col>
                  <Col xs={12} sm={6}>
                    <Statistic
                      title="1M 上下文占用（75%自动压缩）"
                      value={`${tStats.last_prompt_tokens ?? 0}`}
                      suffix={`/ 1M (${tStats.context_used_pct ?? 0}%)`}
                    />
                  </Col>
                  <Col xs={12} sm={6}>
                    <Statistic
                      title="累计输入 / 命中"
                      value={`${tStats.total_prompt_tokens ?? 0} / ${tStats.total_cache_hit_tokens ?? 0}`}
                    />
                  </Col>
                  <Col xs={12} sm={6}>
                    <Statistic
                      title="记忆命中 / 历史条数"
                      value={`${tStats.last_memory_hits ?? 0} 条 / ${tStats.history_msgs ?? 0}`}
                    />
                  </Col>
                </Row>
                {tStats.rolling_summary && (
                  <div style={{ marginTop: 8, fontSize: 12, color: '#666' }}>
                    <Tag color="blue">上段会话摘要</Tag>
                    {tStats.rolling_summary}
                  </div>
                )}
              </Card>

              <Card
                title="局域网前端热更新（免插线秒级生效）"
                size="small"
                extra={
                  hotFiles.length > 0 && (
                    <Popconfirm title="清空全部热更新覆盖并还原为 APK 内置前端？" onConfirm={() => handleHotReset('')}>
                      <Button size="small" icon={<RollbackOutlined />}>
                        全部还原内置
                      </Button>
                    </Popconfirm>
                  )
                }
              >
                <Space wrap style={{ width: '100%', marginBottom: hotFiles.length ? 10 : 0 }}>
                  <Input
                    style={{ width: 260 }}
                    value={hotPath}
                    onChange={(e) => setHotPath(e.target.value)}
                    placeholder="目标路径，如 static/index.html"
                  />
                  <label style={{ display: 'inline-block' }}>
                    <input type="file" style={{ display: 'none' }} onChange={handleHotUploadFile} />
                    <Button type="primary" icon={<UploadOutlined />} loading={hotUploading} onClick={(e) => e.currentTarget.previousSibling.click()}>
                      选择文件并热更新
                    </Button>
                  </label>
                  <Text type="secondary" style={{ fontSize: 12 }}>
                    上传后自动推送刷新设备画面，无需重新打包 APK
                  </Text>
                </Space>
                {hotFiles.length > 0 && (
                  <Space direction="vertical" size={6} style={{ width: '100%' }}>
                    {hotFiles.map((f) => (
                      <div key={f.path} style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', padding: '4px 10px', background: '#fafafa', borderRadius: 6 }}>
                        <Space>
                          <Tag color="processing">已覆盖</Tag>
                          <Text code>{f.path}</Text>
                          <Text type="secondary" style={{ fontSize: 12 }}>{(f.size / 1024).toFixed(1)} KB</Text>
                        </Space>
                        <Button size="small" type="link" danger onClick={() => handleHotReset(f.path)}>
                          还原
                        </Button>
                      </div>
                    ))}
                  </Space>
                )}
              </Card>

              <Card title="远程对话（让桌上的小鱼开口）" size="small">
                <Space.Compact style={{ width: '100%' }}>
                  <Input
                    value={chatInput}
                    onChange={(e) => setChatInput(e.target.value)}
                    onPressEnter={handleRemoteChat}
                    placeholder="输入一句话发给桌上的小鱼（支持查联网、调亮度音量）…"
                  />
                  <Button
                    type="primary"
                    icon={<SendOutlined />}
                    loading={chatSending}
                    onClick={handleRemoteChat}
                  >
                    发送
                  </Button>
                </Space.Compact>
                {chatReply && (
                  <div
                    style={{
                      marginTop: 12,
                      padding: '10px 14px',
                      background: '#f5f7fa',
                      borderRadius: 8,
                      lineHeight: 1.6,
                    }}
                  >
                    <Text strong>小鱼：</Text>
                    <Text>{chatReply}</Text>
                  </div>
                )}
              </Card>
            </Space>
          )}

          {menuKey === 'basic' && (
            <Card
              title="基础与密钥设置"
              extra={
                <Button type="primary" icon={<SaveOutlined />} loading={saving} onClick={handleSaveConfig}>
                  保存配置
                </Button>
              }
            >
              <Form layout="vertical" style={{ maxWidth: 640 }}>
                <Form.Item
                  label={
                    <Space>
                      <span>DeepSeek API Key</span>
                      <Tag color={cfg.deepseek_api_key_set ? 'green' : 'default'}>
                        {cfg.deepseek_api_key_mask ? `已配置 ${cfg.deepseek_api_key_mask}` : '未设置'}
                      </Tag>
                    </Space>
                  }
                >
                  <Input.Password
                    value={dsKey}
                    onChange={(e) => setDsKey(e.target.value)}
                    placeholder="输入新 Key 以更新，留空则保持不变"
                  />
                </Form.Item>

                <Row gutter={16}>
                  <Col span={12}>
                    <Form.Item label="DeepSeek 模型">
                      <Input value={dsModel} onChange={(e) => setDsModel(e.target.value)} />
                    </Form.Item>
                  </Col>
                  <Col span={12}>
                    <Form.Item label="默认音色">
                      <Select
                        value={defaultVoice}
                        onChange={setDefaultVoice}
                        options={[
                          { value: 'ds_stella', label: '海星 · DeepSeek官方（流式）' },
                          { value: 'mimo_bingtang_energetic', label: '冰糖 · 元气少女（MiMo）' },
                          { value: 'mimo_bingtang_tsundere', label: '冰糖 · 俏皮傲娇（MiMo）' },
                        ]}
                      />
                    </Form.Item>
                  </Col>
                </Row>

                <Row gutter={16}>
                  <Col span={12}>
                    <Form.Item
                      label="思考模式 (thinking)"
                      extra="关闭时秒回最省钱；开启后输出思维链更精准"
                    >
                      <Switch
                        checked={thinkingEnabled}
                        onChange={setThinkingEnabled}
                        checkedChildren="开启"
                        unCheckedChildren="关闭"
                      />
                    </Form.Item>
                  </Col>
                  <Col span={12}>
                    <Form.Item label="思考强度 (reasoning_effort)">
                      <Select
                        disabled={!thinkingEnabled}
                        value={reasoningEffort}
                        onChange={setReasoningEffort}
                        options={[
                          { value: 'low', label: 'low（轻度思考 · 较快）' },
                          { value: 'high', label: 'high（深度思考 · 默认）' },
                          { value: 'max', label: 'max（极限思考 · 最慢）' },
                        ]}
                      />
                    </Form.Item>
                  </Col>
                </Row>

                <Form.Item
                  label={
                    <Space>
                      <span>小米 MiMo-V2.5-TTS Key（可选）</span>
                      <Tag color={cfg.mimo_api_key_set ? 'green' : 'default'}>
                        {cfg.mimo_api_key_mask ? `已配置 ${cfg.mimo_api_key_mask}` : '未设置'}
                      </Tag>
                    </Space>
                  }
                >
                  <Input.Password
                    value={mmKey}
                    onChange={(e) => setMmKey(e.target.value)}
                    placeholder="留空则保持不变"
                  />
                </Form.Item>

                <Divider orientation="left" plain>
                  GPS 实时定位（已取代预设城市）
                </Divider>

                <Form.Item label="当前 GPS 定位状态">
                  <Space wrap>
                    <Tag color={gpsInfo.ok ? 'green' : 'orange'}>
                      {gpsInfo.ok ? `${gpsInfo.city || '已定位'} (${gpsInfo.lat}, ${gpsInfo.lon})` : '等待 GPS / 网络定位'}
                    </Tag>
                    {gpsInfo.provider && <Tag>{gpsInfo.provider}</Tag>}
                    {gpsInfo.accuracy_m != null && <Tag>精度 ±{gpsInfo.accuracy_m}m</Tag>}
                    <Button size="small" icon={<ReloadOutlined />} onClick={handleGpsRefresh}>
                      立即刷新 GPS
                    </Button>
                  </Space>
                </Form.Item>

                <Divider orientation="left" plain>
                  本地 3D-Speaker 声纹识别
                </Divider>

                <Row gutter={16}>
                  <Col span={12}>
                    <Form.Item label="严格模式（仅响应已录入声纹）" extra="开启后可过滤电视、视频和旁人声音">
                      <Switch checked={speakerStrict} onChange={setSpeakerStrict} checkedChildren="开启" unCheckedChildren="关闭" />
                    </Form.Item>
                  </Col>
                  <Col span={12}>
                    <Form.Item label="匹配阈值（0.45~0.75，默认 0.56）">
                      <InputNumber
                        style={{ width: '100%' }}
                        min={0.35}
                        max={0.85}
                        step={0.02}
                        value={speakerThreshold}
                        onChange={(v) => setSpeakerThreshold(v ?? 0.56)}
                      />
                    </Form.Item>
                  </Col>
                </Row>

                <Form.Item
                  label={
                    <Space>
                      <span>录入新声纹样本</span>
                      {speakersInfo.last_speaker && (
                        <Tag color="blue">最近识别：{speakersInfo.last_speaker} ({speakersInfo.last_score})</Tag>
                      )}
                    </Space>
                  }
                >
                  <Space wrap style={{ marginBottom: 10 }}>
                    <Input
                      style={{ width: 160 }}
                      value={enrollName}
                      onChange={(e) => setEnrollName(e.target.value)}
                      placeholder="称呼，如 主人 / 女朋友"
                    />
                    {speakersInfo.enrolling ? (
                      <Button danger onClick={handleCancelEnroll}>
                        正在等待「{speakersInfo.enrolling}」说话…（点击取消）
                      </Button>
                    ) : (
                      <Button type="primary" onClick={handleStartEnroll}>
                        开始录入声纹（连说 3 句自动保存）
                      </Button>
                    )}
                  </Space>
                  <div>
                    {(speakersInfo.speakers || []).length === 0 ? (
                      <Text type="secondary" style={{ fontSize: 12 }}>暂未录入声纹，可录入 2~3 句提高准确度</Text>
                    ) : (
                      <Space wrap>
                        {(speakersInfo.speakers || []).map((sp) => (
                          <Tag
                            key={sp.name}
                            color="cyan"
                            closable
                            onClose={(e) => {
                              e.preventDefault();
                              handleDeleteSpeaker(sp.name);
                            }}
                          >
                            {sp.name}（{sp.samples} 条样本）
                          </Tag>
                        ))}
                      </Space>
                    )}
                  </div>
                </Form.Item>

                <Divider orientation="left" plain>
                  本地 SFace 人脸识别（128 维纯离线 · 与声纹双模态融合）
                </Divider>

                <Row gutter={16}>
                  <Col span={12}>
                    <Form.Item label="人脸相似度阈值（0.25~0.65，默认 0.38）">
                      <InputNumber
                        style={{ width: '100%' }}
                        min={0.25}
                        max={0.75}
                        step={0.02}
                        value={faceThreshold}
                        onChange={(v) => setFaceThreshold(v ?? 0.38)}
                      />
                    </Form.Item>
                  </Col>
                  <Col span={12}>
                    <Form.Item label="最近识别结果">
                      <Space>
                        <Tag color={facesInfo.last_name && facesInfo.last_name !== '陌生人' ? 'green' : 'default'}>
                          {facesInfo.last_name ? `${facesInfo.last_name} (${facesInfo.last_score})` : '尚未识别'}
                        </Tag>
                        <Button size="small" loading={faceBusy} onClick={handleIdentifyFace}>
                          立即识别一次
                        </Button>
                      </Space>
                    </Form.Item>
                  </Col>
                </Row>

                <Form.Item label="录入人脸（自动抓拍 3 帧，支持多人）">
                  <Space wrap style={{ marginBottom: 10 }}>
                    <Input
                      style={{ width: 160 }}
                      value={faceEnrollName}
                      onChange={(e) => setFaceEnrollName(e.target.value)}
                      placeholder="称呼，如 主人 / 女朋友"
                    />
                    <Button type="primary" loading={faceBusy} onClick={handleEnrollFace}>
                      一键录入人脸（自动抓拍 3 帧）
                    </Button>
                  </Space>
                  <div>
                    {(facesInfo.faces || []).length === 0 ? (
                      <Text type="secondary" style={{ fontSize: 12 }}>暂未录入人脸，录入后每次护屏检测/唤醒都会自动认出是谁坐在桌前</Text>
                    ) : (
                      <Space wrap>
                        {(facesInfo.faces || []).map((fc) => (
                          <Tag
                            key={fc.name}
                            color="purple"
                            closable
                            onClose={(e) => {
                              e.preventDefault();
                              handleDeleteFace(fc.name);
                            }}
                          >
                            {fc.name}（{fc.samples} 帧样本）
                          </Tag>
                        ))}
                      </Space>
                    )}
                  </div>
                </Form.Item>
              </Form>
            </Card>
          )}

          {menuKey === 'schedule' && (
            <Space direction="vertical" size={16} style={{ width: '100%' }}>
              <Card
                title="倒计时卡片管理"
                extra={
                  <Space>
                    <Button
                      icon={<PlusOutlined />}
                      onClick={() =>
                        setCountdowns([...countdowns, { id: `cd_${Date.now()}`, label: '', month: 1, day: 1 }])
                      }
                    >
                      添加一项
                    </Button>
                    <Button type="primary" icon={<SaveOutlined />} loading={saving} onClick={handleSaveConfig}>
                      保存配置
                    </Button>
                  </Space>
                }
              >
                <Space direction="vertical" size={10} style={{ width: '100%', maxWidth: 640 }}>
                  {countdowns.map((item, idx) => (
                    <Row gutter={10} key={item.id || idx} align="middle">
                      <Col flex="1">
                        <Input
                          placeholder="事件名称（如考研）"
                          value={item.label}
                          onChange={(e) => {
                            const next = [...countdowns];
                            next[idx] = { ...next[idx], label: e.target.value };
                            setCountdowns(next);
                          }}
                        />
                      </Col>
                      <Col>
                        <InputNumber
                          min={1}
                          max={12}
                          addonAfter="月"
                          style={{ width: 96 }}
                          value={item.month}
                          onChange={(v) => {
                            const next = [...countdowns];
                            next[idx] = { ...next[idx], month: v || 1 };
                            setCountdowns(next);
                          }}
                        />
                      </Col>
                      <Col>
                        <InputNumber
                          min={1}
                          max={31}
                          addonAfter="日"
                          style={{ width: 96 }}
                          value={item.day}
                          onChange={(v) => {
                            const next = [...countdowns];
                            next[idx] = { ...next[idx], day: v || 1 };
                            setCountdowns(next);
                          }}
                        />
                      </Col>
                      <Col>
                        <Popconfirm
                          title="确认删除此倒计时？"
                          onConfirm={() => setCountdowns(countdowns.filter((_, i) => i !== idx))}
                        >
                          <Button danger icon={<DeleteOutlined />} />
                        </Popconfirm>
                      </Col>
                    </Row>
                  ))}
                </Space>
              </Card>

              <Card title={<Space><BellOutlined /><span>定时提醒管理（断电持久化）</span></Space>}>
                <Space wrap style={{ marginBottom: 12 }}>
                  <InputNumber min={1} max={1440} value={remMins} onChange={(v) => setRemMins(v || 30)} addonAfter="分钟后" style={{ width: 132 }} />
                  <Input
                    style={{ width: 260 }}
                    value={remMsg}
                    onChange={(e) => setRemMsg(e.target.value)}
                    onPressEnter={handleAddReminder}
                    placeholder="提醒内容，例如：喝水 / 做一套英语真题"
                  />
                  <Button type="primary" icon={<PlusOutlined />} onClick={handleAddReminder}>
                    添加提醒
                  </Button>
                </Space>
                {reminders.length === 0 ? (
                  <Text type="secondary" style={{ display: 'block', fontSize: 13 }}>当前没有待触发提醒（也可直接对小鱼说“30分钟后提醒我喝水”）</Text>
                ) : (
                  <Space direction="vertical" size={8} style={{ width: '100%', maxWidth: 640 }}>
                    {reminders.map((r) => (
                      <div key={r.id} style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', padding: '6px 12px', background: '#fafafa', borderRadius: 8 }}>
                        <Space>
                          <Tag color={r.fired ? 'default' : 'blue'}>{r.fired ? '已触发' : `${r.due_str} (${r.remaining_min}分后)`}</Tag>
                          <Text delete={r.fired}>{r.message}</Text>
                        </Space>
                        <Button size="small" danger icon={<DeleteOutlined />} onClick={() => handleDeleteReminder(r.id)} />
                      </div>
                    ))}
                  </Space>
                )}
              </Card>

              <Card
                title="OLED 人脸护屏与在位智能关怀"
                extra={
                  <Button type="primary" icon={<SaveOutlined />} loading={saving} onClick={handleSaveConfig}>
                    保存配置
                  </Button>
                }
              >
                <Form layout="vertical" style={{ maxWidth: 520 }}>
                  <Form.Item label="启用定时前摄人脸检测自动熄屏 / 亮屏">
                    <Switch checked={presEnabled} onChange={setPresEnabled} />
                  </Form.Item>
                  <Row gutter={16}>
                    <Col span={12}>
                      <Form.Item label="检测间隔（分钟）">
                        <InputNumber
                          min={1}
                          max={60}
                          style={{ width: '100%' }}
                          value={presInterval}
                          onChange={(v) => setPresInterval(v || 5)}
                        />
                      </Form.Item>
                    </Col>
                    <Col span={12}>
                      <Form.Item label="连续无人几次后熄屏">
                        <InputNumber
                          min={1}
                          max={10}
                          style={{ width: '100%' }}
                          value={presMisses}
                          onChange={(v) => setPresMisses(v || 2)}
                        />
                      </Form.Item>
                    </Col>
                  </Row>
                  <Divider orientation="left" plain>在位智能关怀（仅检测到人在桌前时播报）</Divider>
                  <Row gutter={16}>
                    <Col span={12}>
                      <Form.Item label="降温/降雨/久坐关怀" extra="人离开桌前时完全静音不打扰">
                        <Switch checked={smartCareEnabled} onChange={setSmartCareEnabled} checkedChildren="开启" unCheckedChildren="关闭" />
                      </Form.Item>
                    </Col>
                    <Col span={12}>
                      <Form.Item label="久坐提醒阈值（分钟，0为关闭）">
                        <InputNumber
                          min={0}
                          max={360}
                          style={{ width: '100%' }}
                          value={sitCareMinutes}
                          onChange={(v) => setSitCareMinutes(v ?? 90)}
                        />
                      </Form.Item>
                    </Col>
                  </Row>
                  <Row gutter={16}>
                    <Col span={12}>
                      <Form.Item label="离座归来专属轻问候" extra="人脸认出本人归来时挥手并轻声打招呼">
                        <Space>
                          <Switch checked={returnGreetEnabled} onChange={setReturnGreetEnabled} checkedChildren="开启" unCheckedChildren="关闭" />
                          <Button
                            size="small"
                            onClick={async () => {
                              message.loading({ content: '正在识别人脸并试播归来问候…', key: 'rg' });
                              const r = await fetch('/api/return_greet/test', { method: 'POST' }).then((x) => x.json()).catch(() => ({}));
                              if (r.ok) message.success({ content: `已向「${r.name}」问候：${r.reply}`, key: 'rg' });
                              else message.warning({ content: r.error || '试播失败', key: 'rg' });
                            }}
                          >
                            试播一次
                          </Button>
                        </Space>
                      </Form.Item>
                    </Col>
                    <Col span={12}>
                      <Form.Item label="离座多久后归来触发（分钟）">
                        <InputNumber
                          min={5}
                          max={240}
                          style={{ width: '100%' }}
                          value={returnGreetAwayMin}
                          onChange={(v) => setReturnGreetAwayMin(v ?? 30)}
                        />
                      </Form.Item>
                    </Col>
                  </Row>
                </Form>
              </Card>
            </Space>
          )}

          {menuKey === 'notes' && (
            <Space direction="vertical" size={16} style={{ width: '100%' }}>
              <Card
                title="本地个人笔记 / 考研资料库（RAG 语音抽背）"
                extra={
                  <Space>
                    <label style={{ display: 'inline-block' }}>
                      <input
                        type="file"
                        accept=".md,.txt"
                        style={{ display: 'none' }}
                        onChange={async (e) => {
                          const f = e.target.files && e.target.files[0];
                          e.target.value = '';
                          if (!f) return;
                          const text = await f.text();
                          const r = await fetch('/api/notes', {
                            method: 'POST',
                            headers: { 'Content-Type': 'application/json' },
                            body: JSON.stringify({ file: f.name, content: text }),
                          }).then((x) => x.json());
                          if (r.ok) {
                            message.success(`已导入笔记 ${f.name}`);
                            setActiveNote(f.name);
                            setNoteDraft(text);
                            loadAll(true);
                          } else {
                            message.error(r.error || '导入失败');
                          }
                        }}
                      />
                      <Button icon={<UploadOutlined />} onClick={(e) => e.currentTarget.previousSibling.click()}>
                        导入 .md / .txt
                      </Button>
                    </label>
                    {activeNote && (
                      <Button
                        type="primary"
                        icon={<SaveOutlined />}
                        onClick={async () => {
                          const r = await fetch('/api/notes', {
                            method: 'POST',
                            headers: { 'Content-Type': 'application/json' },
                            body: JSON.stringify({ file: activeNote, content: noteDraft }),
                          }).then((x) => x.json());
                          if (r.ok) {
                            message.success(`已保存 ${activeNote}`);
                            loadAll(true);
                          }
                        }}
                      >
                        保存当前笔记
                      </Button>
                    )}
                  </Space>
                }
              >
                <Space wrap style={{ marginBottom: 12 }}>
                  <Input
                    style={{ width: 220 }}
                    value={newNoteName}
                    onChange={(e) => setNewNoteName(e.target.value)}
                    placeholder="新建文件名，如 政治背诵.md"
                  />
                  <Button
                    icon={<PlusOutlined />}
                    onClick={async () => {
                      let fn = newNoteName.trim();
                      if (!fn) return message.warning('请输入文件名');
                      if (!fn.endsWith('.md') && !fn.endsWith('.txt')) fn += '.md';
                      const r = await fetch('/api/notes', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ file: fn, content: `# ${fn.replace(/\.(md|txt)$/, '')}\n\n` }),
                      }).then((x) => x.json());
                      if (r.ok) {
                        setNewNoteName('');
                        setActiveNote(fn);
                        setNoteDraft(`# ${fn.replace(/\.(md|txt)$/, '')}\n\n`);
                        loadAll(true);
                      } else {
                        message.error(r.error || '创建失败');
                      }
                    }}
                  >
                    新建笔记
                  </Button>
                  <Text type="secondary" style={{ fontSize: 12 }}>
                    上传后直接对小鱼喊「小鱼小鱼，抽背一下我笔记里的 xxx」即可语音检索背诵
                  </Text>
                </Space>

                {(notesData.files || []).length > 0 ? (
                  <>
                    <Space wrap style={{ marginBottom: 10 }}>
                      {(notesData.files || []).map((nf) => (
                        <Tag
                          key={nf.name}
                          color={activeNote === nf.name ? 'blue' : 'default'}
                          style={{ cursor: 'pointer', padding: '3px 10px' }}
                          closable
                          onClick={() => {
                            setActiveNote(nf.name);
                            setNoteDraft((notesData.contents && notesData.contents[nf.name]) || '');
                          }}
                          onClose={async (e) => {
                            e.preventDefault();
                            await fetch('/api/notes/delete', {
                              method: 'POST',
                              headers: { 'Content-Type': 'application/json' },
                              body: JSON.stringify({ file: nf.name }),
                            });
                            if (activeNote === nf.name) { setActiveNote(''); setNoteDraft(''); }
                            loadAll(true);
                          }}
                        >
                          {nf.name}（{nf.chars}字）
                        </Tag>
                      ))}
                    </Space>
                    <Input.TextArea
                      rows={12}
                      value={noteDraft}
                      onChange={(e) => setNoteDraft(e.target.value)}
                      placeholder="在这里编辑笔记内容，按空行分段效果最佳…"
                      style={{ fontFamily: 'ui-monospace, SFMono-Regular, Menlo, monospace', fontSize: 13 }}
                    />
                  </>
                ) : (
                  <Text type="secondary">还没有上传笔记，点右上角「导入 .md / .txt」或新建一份吧。</Text>
                )}
              </Card>

              <Card title="本地 RAG 检索测试" size="small">
                <Input.Search
                  value={noteSearchQ}
                  onChange={(e) => setNoteSearchQ(e.target.value)}
                  onSearch={async (q) => {
                    const r = await fetch('/api/notes/search', {
                      method: 'POST',
                      headers: { 'Content-Type': 'application/json' },
                      body: JSON.stringify({ query: q }),
                    }).then((x) => x.json());
                    setNoteHits(r.hits || []);
                    if (!(r.hits || []).length) message.info('未命中相关笔记段落');
                  }}
                  enterButton="测试检索"
                  placeholder="输入关键词测试本地毫秒召回效果…"
                />
                {noteHits.length > 0 && (
                  <Space direction="vertical" size={8} style={{ width: '100%', marginTop: 12 }}>
                    {noteHits.map((h, i) => (
                      <div key={i} style={{ padding: '8px 12px', background: '#f5f7fa', borderRadius: 8 }}>
                        <Space style={{ marginBottom: 4 }}>
                          <Tag color="blue">{h.file}</Tag>
                          <Tag color="green">相关度 {h.score}</Tag>
                        </Space>
                        <div style={{ fontSize: 13, whiteSpace: 'pre-wrap' }}>{h.snippet}</div>
                      </div>
                    ))}
                  </Space>
                )}
              </Card>
            </Space>
          )}

          {menuKey === 'memory' && (
            <Card
              title="人设与记忆日记"
              extra={
                <Space>
                  <Button icon={<ThunderboltOutlined />} loading={distilling} onClick={handleDistillMemory}>
                    立即提炼今日记忆
                  </Button>
                  <Button type="primary" icon={<SaveOutlined />} onClick={handleSaveMemory}>
                    保存当前文档
                  </Button>
                </Space>
              }
            >
              <Tabs
                activeKey={activeMemFile}
                onChange={(k) => {
                  setActiveMemFile(k);
                  setMemDraft((memory.contents && memory.contents[k]) || '');
                }}
                items={(memory.files || ['SOUL.md', 'USER.md']).slice(0, 8).map((fn) => ({
                  key: fn,
                  label: memLabelMap[fn] || (fn === memory.today ? `今日日记 (${fn})` : fn),
                }))}
              />
              <Input.TextArea
                rows={16}
                value={memDraft}
                onChange={(e) => setMemDraft(e.target.value)}
                style={{ fontFamily: 'ui-monospace, SFMono-Regular, Menlo, monospace', fontSize: 13 }}
              />
            </Card>
          )}

          {menuKey === 'logs' && (
            <Space direction="vertical" size={16} style={{ width: '100%' }}>
              <Card title="硬件传感器开关与灵敏度（实时生效）">
                <Row gutter={[20, 16]} align="middle">
                  <Col xs={24} md={12}>
                    <Space direction="vertical" size={12} style={{ width: '100%' }}>
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                        <span>敲桌双击静音唤醒</span>
                        <Switch
                          checked={!!sensorsCfg.double_tap_enabled}
                          onChange={(v) => handleSaveSensors({ ...sensorsCfg, double_tap_enabled: v })}
                        />
                      </div>
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                        <span>敲桌双击灵敏度</span>
                        <Select
                          style={{ width: 170 }}
                          value={sensorsCfg.double_tap_sensitivity || 'medium'}
                          onChange={(v) => handleSaveSensors({ ...sensorsCfg, double_tap_sensitivity: v })}
                          options={[
                            { value: 'low', label: '低（防误触/硬桌）' },
                            { value: 'medium', label: '中（标准推荐）' },
                            { value: 'high', label: '高（轻敲即醒/厚垫）' },
                          ]}
                        />
                      </div>
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                        <span>隔空挥手手势（单挥打断/双挥切主题）</span>
                        <Switch
                          checked={!!sensorsCfg.air_wave_enabled}
                          onChange={(v) => handleSaveSensors({ ...sensorsCfg, air_wave_enabled: v })}
                        />
                      </div>
                    </Space>
                  </Col>
                  <Col xs={24} md={12}>
                    <Space direction="vertical" size={12} style={{ width: '100%' }}>
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                        <span>屏幕朝下「禅意息屏」与翻正唤醒</span>
                        <Switch
                          checked={!!sensorsCfg.face_down_sleep_enabled}
                          onChange={(v) => handleSaveSensors({ ...sensorsCfg, face_down_sleep_enabled: v })}
                        />
                      </div>
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                        <span>陀螺仪 3D 视差景深（背景/立绘/浮窗分层）</span>
                        <Switch
                          checked={!!sensorsCfg.gyro_parallax_enabled}
                          onChange={(v) => handleSaveSensors({ ...sensorsCfg, gyro_parallax_enabled: v })}
                        />
                      </div>
                      <Text type="secondary" style={{ fontSize: 12 }}>
                        陀螺仪视差采用硬件融合旋转矢量，静置自动归零无漂移，拿起或轻晃支架时呈现分层裸眼 3D 景深。
                      </Text>
                    </Space>
                  </Col>
                </Row>
              </Card>

              <Card title="个人数据一键备份与恢复（声纹 · 人脸 · 记忆 · 笔记 · 配置）">
                <Space wrap>
                  <Button type="primary" icon={<SaveOutlined />} loading={backupBusy} onClick={handleExportBackup}>
                    一键导出完整备份 (.json)
                  </Button>
                  <Button
                    icon={<UploadOutlined />}
                    loading={backupBusy}
                    onClick={() => document.getElementById('backupFileInput')?.click()}
                  >
                    导入备份文件恢复
                  </Button>
                  <input
                    id="backupFileInput"
                    type="file"
                    accept=".json"
                    style={{ display: 'none' }}
                    onChange={(e) => {
                      const f = e.target.files?.[0];
                      if (f) handleImportBackup(f);
                      e.target.value = '';
                    }}
                  />
                </Space>
                <Text type="secondary" style={{ display: 'block', marginTop: 10, fontSize: 12 }}>
                  备份包含全部已录声纹特征、人脸特征、人设/记忆日记、考研笔记 RAG、倒计时、提醒与基础配置，换机或重装后可秒级无损恢复。
                </Text>
              </Card>

              <Card
                title="实时运行事件日志（声纹 / 人脸 / 传感器 / 网络 / RAG）"
                extra={
                  <Space>
                    <Select
                      size="small"
                      style={{ width: 120 }}
                      value={logCat}
                      onChange={setLogCat}
                      options={[
                        { value: 'all', label: '全部分类' },
                        { value: 'speaker', label: '声纹识别' },
                        { value: 'face', label: '人脸识别' },
                        { value: 'sensor', label: '硬件传感器' },
                        { value: 'rag', label: '笔记 RAG' },
                        { value: 'poke', label: '戳一戳' },
                        { value: 'net', label: '网络/离线' },
                        { value: 'backup', label: '备份/恢复' },
                        { value: 'system', label: '系统自愈' },
                      ]}
                    />
                    <Button size="small" icon={<ReloadOutlined />} onClick={loadLogs}>刷新</Button>
                    <Button size="small" danger icon={<DeleteOutlined />} onClick={handleClearLogs}>清空</Button>
                  </Space>
                }
              >
                <div style={{ maxHeight: 380, overflowY: 'auto', fontFamily: 'ui-monospace, Menlo, monospace', fontSize: 12.5 }}>
                  {(logsList || [])
                    .filter((row) => logCat === 'all' || row.cat === logCat)
                    .map((row, idx) => (
                      <div key={idx} style={{ padding: '6px 8px', borderBottom: '1px solid #f0f0f0', display: 'flex', gap: 10, alignItems: 'center' }}>
                        <Text type="secondary" style={{ flexShrink: 0 }}>{row.time}</Text>
                        <Tag color={row.cat === 'face' ? 'cyan' : row.cat === 'speaker' ? 'purple' : row.cat === 'sensor' ? 'blue' : row.cat === 'net' ? 'orange' : 'geekblue'}>
                          {row.cat}
                        </Tag>
                        <span>{row.msg}</span>
                      </div>
                    ))}
                  {(logsList || []).filter((row) => logCat === 'all' || row.cat === logCat).length === 0 && (
                    <Text type="secondary">暂无日志记录（发生声纹/人脸识别、敲桌、戳一戳或 RAG 检索后将实时显示在这里）</Text>
                  )}
                </div>
              </Card>
            </Space>
          )}
        </Content>
      </Layout>
    </Layout>
  );
}
