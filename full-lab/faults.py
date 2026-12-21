"""Вставки только в одноразовую копию тестового приложения."""
from pathlib import Path
root = Path("app/src/main/java/com/lesovod/mobile/data")


def insert(name, needle, code):
    p = root / name
    s = p.read_text()
    assert s.count(needle) == 1, needle
    p.write_text(s.replace(needle, code))


manager = "repository/OfflineQueueManager.kt"
store = "local/PendingActionStore.kt"
insert(manager, "        connectivityObserver.start()", "        // Проверяем только штатную планировку WorkManager")
insert(manager, "                    _pending.value = visible()\n                    flush()", "                    _pending.value = visible()")
insert(manager, "val file = File.createTempFile", 'labFault("before_photo")\n            val file = File.createTempFile')
insert(manager, "check(stream.copyTo(it) > 0); it.fd.sync()", '''val first = stream.read()
                check(first >= 0)
                it.write(first)
                labFault("partial_photo")
                stream.copyTo(it)
                it.fd.sync()
                labFault("synced_photo")''')
insert(manager, "        store.add(action)", '        store.add(action)\n        labFault("after_draft")')
insert(store, "            replace(staged, current)", '            labFault("before_commit")\n            replace(staged, current)')
insert(manager, "        QueueDeliveryWorker.schedule(appContext)", '        labFault("before_work")\n        QueueDeliveryWorker.schedule(appContext)')
insert(store, "            replace(temp,target)", '''            if (target == current) labFault("before_replace")
            replace(temp,target)
            if (target == current) labFault("after_replace")''')
for name in (manager, store):
    p = root / name
    with p.open("a") as f:
        f.write('''
private fun labFault(point: String) {
    val flag = java.io.File("/data/data/com.lesovod.mobile.lab/files/fault")
    if (flag.exists() && flag.readText().trim() == point) {
        java.io.File(flag.parentFile, "hit").writeText(point)
        android.os.Process.killProcess(android.os.Process.myPid())
    }
}
''')
