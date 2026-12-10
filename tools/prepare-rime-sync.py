"""Stage a pinned upstream Rime plugin and apply Qiwo's native sync controls."""
from pathlib import Path
import shutil, sys
source, target, core = map(Path, sys.argv[1:4])
if target.exists(): shutil.rmtree(target)
shutil.copytree(source, target, ignore=shutil.ignore_patterns('.git'))
shutil.copy2(core / 'native/rime_sync.h', target / 'src/qiwo-rime-sync-native.h')
p=target/'src/rimeengine.h';s=p.read_text()
s=s.replace('#include <cstdint>','#include <cstdint>\n#include <future>\n#include <fcitx-utils/misc.h>',1)
pos=s.index('class RimeEngine final');s=s[:pos]+'''FCITX_CONFIGURATION(
    QiwoSyncStatus,
    fcitx::Option<std::string> phase{this, "Phase", "", "idle"};
    fcitx::Option<bool> quiet{this, "Quiet", "", false};
    fcitx::Option<std::string> operation{this, "Operation", "", ""};
    fcitx::Option<bool> lease{this, "Lease", "", false};
    fcitx::Option<std::string> protocol{this, "Protocol", "", "qiwo-sync-apply-v1"};);

'''+s[pos:]
s=s.replace('    const Configuration *getConfig() const override { return &config_; }','''    const Configuration *getConfig() const override { return &config_; }
    const Configuration *getSubConfig(const std::string &path) const override;
    bool qiwoInputIdle() const;
    void qiwoInputActivity() { qiwoLastInput_ = now(CLOCK_MONOTONIC); }
    bool qiwoDictionaryBusy() const { const auto phase = *qiwoStatus_.phase; return phase == "exporting" || phase == "merging" || phase == "deploying"; }
    void qiwoSyncTick();
    void qiwoSyncStart(const std::string &operation);''',1)
s=s.replace('private:\n', '''private:
    mutable QiwoSyncStatus qiwoStatus_;
    uint64_t qiwoLastInput_ = 0;
    std::string qiwoQueued_;
    bool qiwoDone_ = false, qiwoFailed_ = false, qiwoLease_ = false;
    std::future<bool> qiwoExport_;
    std::unique_ptr<EventSourceTime> qiwoTimer_;
''',1);p.write_text(s)
p=target/'src/rimeengine.cpp';s=p.read_text().replace('#include "rimeengine.h"','#include "rimeengine.h"\n#include "qiwo-rime-sync-native.h"\n#include <chrono>\n#include <fcitx-utils/misc.h>',1)
a=s.index('void RimeEngine::keyEvent(');pos=s.index('{',a)+1;s=s[:pos]+'''
    qiwoLastInput_ = now(CLOCK_MONOTONIC);
    if (*qiwoStatus_.phase == "exporting" || *qiwoStatus_.phase == "merging" || *qiwoStatus_.phase == "deploying") return;
'''+s[pos:]
needle='''    } else if (path == "sync") {''';assert needle in s;s=s.replace(needle,'''    } else if (path == "qiwo-export" || path == "qiwo-merge" || path == "qiwo-deploy" || path == "qiwo-reload-device") {
        qiwoSyncStart(path);
    } else if (path == "qiwo-begin-sync") {
        if (qiwoLease_ || qiwoDictionaryBusy() || qiwoQueued_.size()) return;
        qiwoLease_ = true;
    } else if (path == "qiwo-end-sync") {
        qiwoLease_ = false;
    } else if (path == "qiwo-cancel") {
        if (*qiwoStatus_.phase == "waiting-export" || *qiwoStatus_.phase == "waiting-merge" || *qiwoStatus_.phase == "waiting-deploy") {
            qiwoQueued_.clear();qiwoStatus_.phase.setValue("cancelled");
        }
'''+needle,1)
needle='''    if (messageType == "deploy") {''';assert needle in s;s=s.replace(needle,needle+'''
        if (*qiwoStatus_.phase == "merging" || *qiwoStatus_.phase == "deploying") {
            if (messageValue == "success" || messageValue == "failure") {
                qiwoDone_ = true;qiwoFailed_ = messageValue == "failure";
            }
            return;
        }
''',1)
s=s.replace('''    api_->start_maintenance(fullcheck);''','''    if (fullcheck || !qiwo_rime_has_pending_deployment(api_, api_->get_user_data_dir())) api_->start_maintenance(fullcheck);''',1)
a=s.index('RimeEngine::~RimeEngine()');pos=s.index('{',a)+1;s=s[:pos]+'''
    qiwoTimer_.reset();
    if (qiwoExport_.valid()) qiwoExport_.wait();
    if (*qiwoStatus_.phase == "merging") api_->join_maintenance_thread();
'''+s[pos:]
pos=s.index('void RimeEngine::setSubConfig(')
s=s[:pos]+'''const Configuration *RimeEngine::getSubConfig(const std::string &path) const {
    if (path == "qiwo-sync-state") {
        qiwoStatus_.quiet.setValue(qiwoInputIdle());qiwoStatus_.lease.setValue(qiwoLease_);return &qiwoStatus_;
    }
    return nullptr;
}
bool RimeEngine::qiwoInputIdle() const {
    if (qiwoDictionaryBusy()) return false;
    if (api_->is_maintenance_mode() || now(CLOCK_MONOTONIC) - qiwoLastInput_ < 5000000) return false;
    bool composing = false;
    instance_->inputContextManager().foreach([&](InputContext *ic) {
        auto *self = const_cast<RimeEngine*>(this);
        auto *context = self->state(ic);
        auto session = context ? context->session(false) : 0;
        RIME_STRUCT(RimeContext, data);
        if (session && api_->get_context(session, &data)) {
            composing |= data.composition.length > 0 || data.menu.num_candidates > 0;
            api_->free_context(&data);
        }
        return !composing;
    });
    return !composing;
}
void RimeEngine::qiwoSyncStart(const std::string &operation) {
    const auto stage = *qiwoStatus_.phase;
    if (stage == "exporting" || stage == "merging" || stage == "waiting-export" || stage == "waiting-merge" || stage == "waiting-deploy" || stage == "deploying") return;
    qiwoQueued_ = operation;qiwoStatus_.operation.setValue(operation);
    qiwoStatus_.phase.setValue(operation == "qiwo-export" ? "waiting-export" : (operation == "qiwo-deploy" || operation == "qiwo-reload-device") ? "waiting-deploy" : "waiting-merge");
    qiwoTimer_ = instance_->eventLoop().addTimeEvent(CLOCK_MONOTONIC, now(CLOCK_MONOTONIC) + 100000, 0,
        [this](EventSourceTime *event, uint64_t) {
            qiwoSyncTick();const auto stage = *qiwoStatus_.phase;
            if (stage == "exporting" || stage == "merging" || stage == "waiting-export" || stage == "waiting-merge" || stage == "waiting-deploy" || stage == "deploying") {
                event->setNextInterval(100000);event->setOneShot();
            }
            return true;
        });
}
void RimeEngine::qiwoSyncTick() {
    auto stage = *qiwoStatus_.phase;
    if (stage == "waiting-export" || stage == "waiting-merge" || stage == "waiting-deploy") {
        if (!qiwoInputIdle()) return;
        releaseAllSession(false);api_->cleanup_all_sessions();qiwoDone_ = qiwoFailed_ = false;
        if (stage == "waiting-deploy") {
            qiwoStatus_.phase.setValue("deploying");auto *api = api_;
            if (qiwoQueued_ == "qiwo-reload-device") {
                try { api_->finalize();rimeStart(false); }
                catch (const std::exception &) { qiwoQueued_.clear();qiwoStatus_.phase.setValue("failed");return; }
                qiwoExport_ = std::async(std::launch::async, [api] { api->join_maintenance_thread();return true; });
                return;
            }
            if (!api_->start_maintenance(true)) { qiwoQueued_.clear();qiwoStatus_.phase.setValue("failed");return; }
            qiwoExport_ = std::async(std::launch::async, [api] {
                api->join_maintenance_thread();return api->deploy_config_file("fcitx5.yaml", "config_version") != 0;
            });
        } else if (stage == "waiting-export") {
            qiwoStatus_.phase.setValue("exporting");auto *api = api_;
            qiwoExport_ = std::async(std::launch::async, [api] { return qiwo_rime_export_own_snapshots(api) != 0; });
        } else {
            qiwoStatus_.phase.setValue("merging");
            if (!qiwo_rime_start_snapshot_merge(api_)) { qiwoQueued_.clear();qiwoStatus_.phase.setValue("failed"); }
        }
    } else if (stage == "exporting" || stage == "deploying") {
        if ((stage != "deploying" || qiwoDone_) && qiwoExport_.valid() && qiwoExport_.wait_for(std::chrono::seconds(0)) == std::future_status::ready)
        {
            const auto ok = qiwoExport_.get() && !qiwoFailed_;
            qiwoQueued_.clear();qiwoStatus_.phase.setValue(ok ? "succeeded" : "failed");
            if (ok && stage == "deploying") { updateAppOptions();updateSchemaMenu();refreshStatusArea(0); }
        }
    } else if (stage == "merging" && qiwoDone_ && !api_->is_maintenance_mode()) {
        api_->join_maintenance_thread();qiwoQueued_.clear();qiwoStatus_.phase.setValue(qiwoFailed_ ? "failed" : "succeeded");
    }
}

'''+s[pos:];p.write_text(s)

# Native menu actions must not race the Kotlin network transaction.
p=target/'src/rimeengine.cpp';s=p.read_text()
a=s.index('void RimeEngine::deploy() {');b=s.index('void RimeEngine::sync(', a)
s=s[:a]+"void RimeEngine::deploy() {\n    if (!qiwoLease_) qiwoSyncStart(\"qiwo-deploy\");\n}\n\n"+s[b:]
a=s.index('void RimeEngine::sync(');pos=s.index('{',a)+1
s=s[:pos]+"\n    if (qiwoLease_) return;\n"+s[pos:]
p.write_text(s)

p=target/'src/rimestate.cpp';s=p.read_text().replace('RimeSessionId RimeState::session(bool requestNewSession) {', 'RimeSessionId RimeState::session(bool requestNewSession) {\n    if (engine_->qiwoDictionaryBusy()) return 0;', 1);p.write_text(s)

import re
p=target/'src/rimestate.cpp';s=p.read_text()
for method in ['keyEvent', 'selectCandidate', 'deleteCandidate']:
    s,count=re.subn(r'(void RimeState::'+method+r'\([^;{}]*\)\s*\{)', r'\1\n    engine_->qiwoInputActivity();',s,count=1)
    assert count==1,method
p.write_text(s)

# Native local-word sync also uses the safe idle reservation.
p=target/'src/rimeengine.cpp';s=p.read_text()
a=s.index('void RimeEngine::sync(');b=s.index('void RimeEngine::updateActionsForSchema(',a)
s=s[:a]+'void RimeEngine::sync(bool userTriggered) {\n    (void)userTriggered;\n    if (!qiwoLease_) qiwoSyncStart("qiwo-merge");\n}\n\n'+s[b:]
p.write_text(s)

# Mobile hitboxes require actual Rime input, not the formatted candidate preedit.
p = target / 'src/rimeengine.h'
s = p.read_text()
pos = s.index('class RimeEngine final')
s = s[:pos] + '''FCITX_CONFIGURATION(
    QiwoInputState,
    fcitx::Option<std::string> schema{this, "Schema", "", ""};
    fcitx::Option<std::string> raw{this, "RawInput", "", ""};
    fcitx::Option<bool> enabled{this, "Enabled", "", false};
    fcitx::Option<bool> optionsAvailable{this, "OptionsAvailable", "", false};
    fcitx::Option<bool> correction{this, "Correction", "", false};
    fcitx::Option<bool> correctionComment{this, "CorrectionComment", "", false};);

''' + s[pos:]
s = s.replace('    bool qiwoInputIdle() const;', '''    bool qiwoInputIdle() const;
    void qiwoApplySettings(RimeSessionId session);''', 1)
s = s.replace('    mutable QiwoSyncStatus qiwoStatus_;', '''    mutable QiwoSyncStatus qiwoStatus_;
    mutable QiwoInputState qiwoInputState_;
    bool qiwoSpellingCorrection_ = true;
    bool qiwoSpellingCorrectionComment_ = false;''', 1)
p.write_text(s)
p = target / 'src/rimeengine.cpp'
s = p.read_text()
needle = '    if (path == "qiwo-sync-state") {'
s = s.replace(needle, '''    if (path == "qiwo-input-state") {
        qiwoInputState_.schema.setValue("");
        qiwoInputState_.raw.setValue("");
        qiwoInputState_.enabled.setValue(false);
        qiwoInputState_.optionsAvailable.setValue(false);
        auto *self = const_cast<RimeEngine *>(this);
        auto *ic = instance_->lastFocusedInputContext();
        if (!ic || !ic->hasFocus() || qiwoDictionaryBusy() || api_->is_maintenance_mode()) return &qiwoInputState_;
        auto *context = self->state(ic);
        auto session = context ? context->session(false) : 0;
        if (!session) return &qiwoInputState_;
        RIME_STRUCT(RimeStatus, status);
        if (api_->get_status(session, &status)) {
            const std::string schema = status.schema_id ? status.schema_id : "";
            qiwoInputState_.schema.setValue(schema);
            // Explicit allowlist: unknown and double-pinyin schemas stay untouched.
            const bool fullPinyin = schema == "rime_frost";
            qiwoInputState_.optionsAvailable.setValue(fullPinyin);
            qiwoInputState_.correction.setValue(api_->get_option(session, "spelling_correction"));
            qiwoInputState_.correctionComment.setValue(api_->get_option(session, "spelling_correction_comment"));
            const char *input = api_->get_input(session);
            const std::string raw = input ? input : "";
            qiwoInputState_.enabled.setValue(fullPinyin && !status.is_ascii_mode &&
                api_->get_caret_pos(session) == raw.size());
            qiwoInputState_.raw.setValue(raw);
            api_->free_status(&status);
        }
        return &qiwoInputState_;
    }
''' + needle, 1)
s = s.replace('    if (path == "deploy") {', '''    if (path == "qiwo-correction-on" || path == "qiwo-correction-off" ||
        path == "qiwo-correction-comment-on" || path == "qiwo-correction-comment-off") {
        if (path == "qiwo-correction-on" || path == "qiwo-correction-off") {
            qiwoSpellingCorrection_ = path == "qiwo-correction-on";
        } else {
            qiwoSpellingCorrectionComment_ = path == "qiwo-correction-comment-on";
        }
        if (!qiwoDictionaryBusy() && !api_->is_maintenance_mode()) {
            instance_->inputContextManager().foreach([&](InputContext *ic) {
                auto *context = state(ic);
                const auto session = context ? context->session(false) : 0;
                if (session) qiwoApplySettings(session);
                return true;
            });
        }
        return;
    }
    if (path == "deploy") {''', 1)
p.write_text(s)
# Apply Android defaults once per newly created session, not on every key: native
# schema-menu option changes must survive until the user changes Android settings.
p = target / 'src/rimeengine.cpp'
s = p.read_text()
s += '''
namespace fcitx::rime {
void RimeEngine::qiwoApplySettings(RimeSessionId session) {
    RIME_STRUCT(RimeStatus, status);
    if (!api_->get_status(session, &status)) return;
    const bool fullPinyin = status.schema_id && std::string(status.schema_id) == "rime_frost";
    api_->free_status(&status);
    if (!fullPinyin) return;
    if (api_->get_option(session, "spelling_correction") != qiwoSpellingCorrection_)
        api_->set_option(session, "spelling_correction", qiwoSpellingCorrection_);
    if (api_->get_option(session, "spelling_correction_comment") != qiwoSpellingCorrectionComment_)
        api_->set_option(session, "spelling_correction_comment", qiwoSpellingCorrectionComment_);
}
}
'''
p.write_text(s)
p = target / 'src/rimestate.cpp'
s = p.read_text().replace('        if (isNewSession) {\n            restore();', '        if (isNewSession) {\n            restore();\n            engine_->qiwoApplySettings(session_->id());', 1)
p.write_text(s)
