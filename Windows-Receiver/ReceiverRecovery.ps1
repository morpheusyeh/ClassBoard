# 恢复任务名称包含当前用户的 SID，安装和移除操作必须指向同一个用户。
param([ValidateSet('Install','Remove','Status')][string]$Mode='Install')
$ErrorActionPreference='Stop'
$identity=[System.Security.Principal.WindowsIdentity]::GetCurrent()
$name='ClassBoard Receiver Recovery '+$identity.User.Value
$exe=Join-Path $PSScriptRoot 'ClassBoard.exe'
$startup=[Environment]::GetFolderPath('Startup')
$link=Join-Path $startup 'ClassBoard-Receiver.lnk'
if($Mode -eq 'Status'){Get-ScheduledTask -TaskName $name;Get-ScheduledTaskInfo -TaskName $name;return}
if($Mode -eq 'Remove'){
    Unregister-ScheduledTask -TaskName $name -Confirm:$false
    Write-Host 'Recovery disabled.';return
}
if(!(Test-Path -LiteralPath $exe -PathType Leaf)){throw 'Place this script next to ClassBoard.exe.'}
$action=New-ScheduledTaskAction -Execute $exe -Argument '--autostart' -WorkingDirectory $PSScriptRoot
$trigger=New-ScheduledTaskTrigger -AtLogOn -User $identity.Name
$trigger.Delay='PT15S'
$principal=New-ScheduledTaskPrincipal -UserId $identity.Name -LogonType Interactive -RunLevel Limited
$settings=New-ScheduledTaskSettingsSet -StartWhenAvailable -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1) -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances IgnoreNew
Register-ScheduledTask -TaskName $name -Action $action -Trigger $trigger -Principal $principal -Settings $settings -Description 'Start the classroom receiver at sign-in and retry abnormal exits. A normal exit ends the session.' -Force | Out-Null
if(Test-Path -LiteralPath $link){
    $shortcut=(New-Object -ComObject WScript.Shell).CreateShortcut($link)
    if($shortcut.TargetPath -eq $exe){Remove-Item -LiteralPath $link}
}
Write-Host 'Recovery enabled for the next sign-in. Keep the application in this directory.'
