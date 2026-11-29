# Copyright (c) 2026 The PQCH developers
# Distributed under the MIT software license, see the accompanying
# file COPYING or http://www.opensource.org/licenses/mit-license.php.
#
# Dá (ou retira) a uma conta do Windows o direito «Bloquear páginas na memória» (SeLockMemoryPrivilege),
# de que o minerador precisa para usar páginas grandes. Serve também no Windows Home, que não tem o secpol.msc:
# usa a mesma função do sistema (LsaAddAccountRights) que o menu do secpol.msc usa nas outras edições.
#
#   (PowerShell como administrador)
#   powershell -ExecutionPolicy Bypass -File .\paginas-grandes-windows.ps1 -Utilizador "DESKTOP-XXXX\nome"
#   powershell -ExecutionPolicy Bypass -File .\paginas-grandes-windows.ps1 -Utilizador "DESKTOP-XXXX\nome" -Retirar
#
# Só mexe neste direito e só nesta conta. Fica ativo depois de reiniciar (ou de terminar e voltar a iniciar a sessão).
param(
    [Parameter(Mandatory = $true)][string]$Utilizador,
    [switch]$Retirar
)
$ErrorActionPreference = "Stop"
$adm = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $adm) { throw "Abre o PowerShell com «Executar como administrador» e corre outra vez." }

Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
using System.Security.Principal;
public static class PqchLsa {
    [StructLayout(LayoutKind.Sequential)] struct LSA_UNICODE_STRING { public ushort Length; public ushort MaximumLength; public IntPtr Buffer; }
    [StructLayout(LayoutKind.Sequential)] struct LSA_OBJECT_ATTRIBUTES { public int Length; public IntPtr RootDirectory; public IntPtr ObjectName; public int Attributes; public IntPtr SecurityDescriptor; public IntPtr SecurityQualityOfService; }
    [DllImport("advapi32.dll")] static extern uint LsaOpenPolicy(IntPtr systemName, ref LSA_OBJECT_ATTRIBUTES attrs, int access, out IntPtr handle);
    [DllImport("advapi32.dll")] static extern uint LsaAddAccountRights(IntPtr handle, byte[] sid, LSA_UNICODE_STRING[] rights, int count);
    [DllImport("advapi32.dll")] static extern uint LsaRemoveAccountRights(IntPtr handle, byte[] sid, bool all, LSA_UNICODE_STRING[] rights, int count);
    [DllImport("advapi32.dll")] static extern uint LsaClose(IntPtr handle);
    [DllImport("advapi32.dll")] static extern int LsaNtStatusToWinError(uint status);
    static int Run(string user, bool add) {
        var sid = (SecurityIdentifier)new NTAccount(user).Translate(typeof(SecurityIdentifier));
        byte[] b = new byte[sid.BinaryLength]; sid.GetBinaryForm(b, 0);
        var oa = new LSA_OBJECT_ATTRIBUTES(); IntPtr h;
        uint r = LsaOpenPolicy(IntPtr.Zero, ref oa, 0x00000010 | 0x00000800, out h); // POLICY_CREATE_ACCOUNT | POLICY_LOOKUP_NAMES
        if (r != 0) return LsaNtStatusToWinError(r);
        const string right = "SeLockMemoryPrivilege";
        var s = new LSA_UNICODE_STRING();
        s.Buffer = Marshal.StringToHGlobalUni(right); s.Length = (ushort)(right.Length * 2); s.MaximumLength = (ushort)(s.Length + 2);
        r = add ? LsaAddAccountRights(h, b, new[] { s }, 1) : LsaRemoveAccountRights(h, b, false, new[] { s }, 1);
        Marshal.FreeHGlobal(s.Buffer); LsaClose(h);
        return LsaNtStatusToWinError(r);
    }
    public static int Add(string user) { return Run(user, true); }
    public static int Remove(string user) { return Run(user, false); }
}
"@

$sid = (New-Object Security.Principal.NTAccount($Utilizador)).Translate([Security.Principal.SecurityIdentifier]).Value
if ($Retirar) { $r = [PqchLsa]::Remove($Utilizador); $o = "retirado de" } else { $r = [PqchLsa]::Add($Utilizador); $o = "dado a" }
if ($r -eq 0) {
    Write-Host "OK: direito «Bloquear páginas na memória» $o $Utilizador ($sid)."
    Write-Host "Reinicia o PC para ficar ativo."
} else {
    throw "Falhou (erro do Windows $r)."
}
