# Owner Full MacBook Air + Mac Mini Declarative Setup & "Sudo Is Push" Decision (2026-12-06)

- **Captured:** 2026-12-06
- **Source:** Owner chat input (verbatim EDN catalog + design alignment responses)
- **Context:** Complete real-world personal Mac fleet desired state spanning MacBook Air (local workstation) and Mac mini (Tailscale headless node).

## Owner Architectural Decisions

1. **Pure pull model for unprivileged reconciliation:** Map `:local` (MacBook Air) to `:workstation` and `"mini"` (Mac mini) to `:compact`; each Mac reconciles itself locally via its user-scope LaunchAgent.
2. **"Sudo is push":** Automated pull runs strictly unprivileged (`Q9`). Privileged (`sudo`) steps (such as `tailscale` system service and `pmset` power settings on Mac mini) are deliberately separated from automated pull and executed only via an explicit, interactive operator push workflow (locally or over SSH).
3. **Private template variables outside git:** Keep placeholders in `state.edn` `:vars` and merge concrete per-operator values from an untracked machine-local override file (`~/.local/state/bb-flux/vars.edn`) so hostnames, usernames, and socket paths stay out of git.

## Verbatim Owner EDN Catalog

```clojure
{:vars
 {:mini-host   "<mac-mini-tailscale-name>"
  :mini-user   "<your-username>"
  :keeper-sock "/path/to/keeper-ssh-agent.sock"}

 :resources
 [;; --- MacBook Air (local) ---
  {:type :brew-bundle :host :local :file "Brewfile"}

  {:type :dir :host :local :path "~/.ssh/config.d" :mode "rwx------"}
  {:type :dir :host :local :path "~/.config/zsh"   :mode "rwx------"}

  {:type :file :host :local
   :path "~/.ssh/config.d/keeper-mini"
   :mode "rw-------"
   :content "Host *\n    IdentityAgent \"{{keeper-sock}}\"\n\nHost mini\n    HostName {{mini-host}}\n    User {{mini-user}}\n    ForwardAgent yes\n    ServerAliveInterval 30\n    ServerAliveCountMax 3\n"}

  {:type :line :host :local
   :path "~/.ssh/config"
   :line "Include config.d/*"
   :position :top}

  {:type :file :host :local
   :path "~/.config/zsh/keeper.zsh"
   :content "[ -S \"{{keeper-sock}}\" ] && export SSH_AUTH_SOCK=\"{{keeper-sock}}\"\n"}

  {:type :line :host :local
   :path "~/.zshrc"
   :line "[ -f ~/.config/zsh/keeper.zsh ] && source ~/.config/zsh/keeper.zsh"}

  {:type :bun-bundle :host :local :dir "~/mac-setup/bun-global"}

  {:type :file :host :local
   :path "~/.config/zsh/bun-global.zsh"
   :content "export PATH=\"$HOME/mac-setup/bun-global/node_modules/.bin:$PATH\"\n"}

  {:type :line :host :local
   :path "~/.zshrc"
   :line "[ -f ~/.config/zsh/bun-global.zsh ] && source ~/.config/zsh/bun-global.zsh"}

  {:type :file :host :local
   :path "~/Library/Application Support/BraveSoftware/Brave-Browser/External Extensions/bfogiafebfohielmmehodmfbbebbbpei.json"
   :content "{\"external_update_url\": \"https://clients2.google.com/service/update2/crx\"}\n"}

  {:type :cmd :host :local
   :name "Start Lima Docker VM"
   :check "limactl list -q | grep -qx docker"
   :apply "limactl start --name=docker --tty=false template://docker"}

  {:type :cmd :host :local
   :name "Configure Docker context for Lima"
   :check "docker context ls -q | grep -qx lima-docker"
   :apply "docker context create lima-docker --docker \"host=unix://$HOME/.lima/docker/sock/docker.sock\" && docker context use lima-docker"}

  ;; --- Mac mini (over Tailscale SSH) ---
  {:type :brew-bundle :host "mini" :file "Brewfile.mini"}

  {:type :brew-service :host "mini" :service "tailscale" :sudo? true}

  {:type :cmd :host "mini"
   :name "Keep Mac mini awake"
   :check "pmset -g custom | grep -q 'sleep[[:space:]]*0'"
   :apply "sudo pmset -a sleep 0 disksleep 0 autorestart 1 womp 1"}]}
```
