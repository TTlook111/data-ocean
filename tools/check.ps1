[CmdletBinding()]
param(
    [ValidateSet('All', 'Java', 'Python', 'Frontend')]
    [string] $Lane = 'All',
    [string] $BaseRef = 'HEAD',
    [switch] $Install,
    [switch] $FullJavaFormat
)

$ErrorActionPreference = 'Stop'
$repository = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path

# 原生工具仍负责校验结果，入口只传递原命令退出状态。
function Invoke-Checked {
    param([string] $Program, [string[]] $Arguments)

    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$Program 返回退出码 $LASTEXITCODE"
    }
}

# 取得相对提交基线的当前 Java 文件，已删除的文件不进入格式检查。
function Get-ChangedJavaFiles {
    Push-Location $repository
    try {
        $base = git rev-parse --verify --end-of-options "$BaseRef^{commit}"
        if ($LASTEXITCODE -ne 0) {
            throw "无法核对 Java 检查基线 $BaseRef"
        }
        $tracked = git -c core.quotepath=false diff --name-only --diff-filter=ACMRT -z $base -- backend/src
        if ($LASTEXITCODE -ne 0) {
            throw '无法读取已跟踪 Java 变更'
        }
        $added = git -c core.quotepath=false ls-files --others --exclude-standard -z -- backend/src
        if ($LASTEXITCODE -ne 0) {
            throw '无法读取新增 Java 文件'
        }
        [string]::Concat([string[]](@($tracked) + @($added))) -split [char]0 |
            Where-Object { $_ -like 'backend/src/*.java' } |
            Sort-Object -Unique
    } finally {
        Pop-Location
    }
}

# Java 使用项目 Wrapper，格式门槛按当前改动检验，全量审计可独立执行。
function Test-Java {
    $files = @()
    if (-not $FullJavaFormat) {
        $files = @(Get-ChangedJavaFiles)
    }
    Push-Location (Join-Path $repository 'backend')
    try {
        $program = if ($IsWindows) { '.\mvnw.cmd' } else { 'bash' }
        $wrapper = if ($IsWindows) { @() } else { @('./mvnw') }
        $options = @($wrapper) + @('-B', '-s', '.mvn/settings.xml')
        if ($FullJavaFormat) {
            Invoke-Checked $program ($options + @('spotless:check'))
        } elseif ($files.Count) {
            # 用完整仓库路径后缀匹配文件，不把其他包的同名类纳入检查。
            $patterns = foreach ($file in $files) {
                '.*' + [regex]::Escape($file.Substring('backend/'.Length)).Replace('/', '[/\\]') + '$'
            }
            $selection = '-DspotlessFiles=' + ($patterns -join ',')
            Invoke-Checked $program ($options + @($selection, 'spotless:check'))
        } else {
            Write-Host "Java 格式检查范围 $BaseRef 下无变更文件"
        }
        Invoke-Checked $program ($options + @('package'))
    } finally {
        Pop-Location
    }
}

# 依赖、静态检查、默认测试路径和构建沿用正式 Python 工程配置。
function Test-Python {
    Push-Location (Join-Path $repository 'python-service')
    try {
        if ($Install) {
            Invoke-Checked 'uv' @('sync', '--locked', '--python', '3.13')
        }
        $options = @('run', '--locked', '--python', '3.13')
        Invoke-Checked 'uv' ($options + @('ruff', 'check', 'src/dataocean_ai', 'tests/unit'))
        Invoke-Checked 'uv' ($options + @('ruff', 'format', '--check', 'src/dataocean_ai', 'tests/unit'))
        Invoke-Checked 'uv' ($options + @('pytest', '-ra'))
        Invoke-Checked 'uv' @('build')
    } finally {
        Pop-Location
    }
}

# npm 脚本保留原有检查和生产构建，CI 按锁文件安装。
function Test-Frontend {
    $npm = if ($IsWindows) { 'npm.cmd' } else { 'npm' }
    Push-Location (Join-Path $repository 'frontend')
    try {
        if ($Install) {
            Invoke-Checked $npm @('ci')
        }
        foreach ($script in 'lint', 'format:check', 'test:run', 'build') {
            Invoke-Checked $npm @('run', $script)
        }
    } finally {
        Pop-Location
    }
}

# 一端失败后仍完成其他独立检查，最终状态包含所有失败端。
$lanes = if ($Lane -eq 'All') { @('Java', 'Python', 'Frontend') } else { @($Lane) }
$failed = @()
foreach ($current in $lanes) {
    Write-Host "== $current =="
    try {
        & "Test-$current"
    } catch {
        $failed += $current
        Write-Error "$current 检查失败 $($_.Exception.Message)" -ErrorAction Continue
    }
}
if ($failed.Count) {
    Write-Host "未通过的端 $($failed -join ', ')"
    exit 1
}
