import AVFoundation
import MapKit
import SwiftUI

@main
@MainActor
struct DriveCopilotApp: App {
    var body: some Scene {
        WindowGroup {
            DriverHome()
        }
    }
}

private enum DriverTab: Hashable { case orders, voice, history, settings }

@MainActor
struct DriverHome: View {
    @StateObject private var model = DriverModel()
    @Environment(\.scenePhase) private var phase
    @Environment(\.colorScheme) private var scheme
    @State private var tab: DriverTab = .orders
    @State private var selected: DriverOrder?
    @State private var showNotices = false
    @State private var showDemand = false

    private var palette: Palette { Palette(dark: scheme == .dark) }

    var body: some View {
        TabView(selection: $tab) {
            NavigationStack {
                screen {
                    if let state = model.state {
                        summary(state)
                        if !state.demand.isEmpty {
                            Button { showDemand = true } label: {
                                Label("Спрос по зонам", systemImage: "map")
                                    .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                            }
                            .buttonStyle(.bordered)
                        }
                        if state.orders.isEmpty {
                            Text("Заказов пока нет").foregroundStyle(.secondary)
                        }
                        ForEach(state.orders) { order in
                            orderCard(order, recommended: order.id == state.recommendation?.id)
                        }
                    }
                }
                .navigationTitle("Заказы")
                .toolbar {
                    Button { showNotices = true } label: {
                        Image(systemName: "bell")
                    }
                    .accessibilityLabel("Уведомления")
                }
            }
            .tabItem { Label("Заказы", systemImage: "list.bullet") }
            .tag(DriverTab.orders)

            NavigationStack {
                screen { assistant }
                    .navigationTitle("Помощник")
            }
            .tabItem { Label("Помощник", systemImage: "mic") }
            .tag(DriverTab.voice)

            NavigationStack {
                screen {
                    if let state = model.state {
                        summary(state)
                        ForEach(Array(state.history.reversed().enumerated()), id: \.offset) { item in
                            VStack(alignment: .leading, spacing: 4) {
                                Text(item.element.speaker == "driver" ? "Вы" : "Помощник")
                                    .font(.caption).foregroundStyle(.secondary)
                                Text(item.element.text)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(14)
                            .background(palette.panel, in: RoundedRectangle(cornerRadius: 16))
                        }
                        if let file = model.logFile {
                            ShareLink(item: file) { Label("Поделиться log.csv", systemImage: "square.and.arrow.up") }
                        } else {
                            Button { Task { await model.exportLog() } } label: {
                                Label("Скачать log.csv", systemImage: "arrow.down.doc")
                            }
                        }
                    }
                }
                .navigationTitle("История смены")
            }
            .tabItem { Label("История", systemImage: "clock") }
            .tag(DriverTab.history)

            NavigationStack {
                DriverSettings(model: model)
                    .navigationTitle("Настройки")
            }
            .tabItem { Label("Ещё", systemImage: "slider.horizontal.3") }
            .tag(DriverTab.settings)
        }
        .tint(palette.accent)
        .task { await model.poll() }
        .onChange(of: phase) { state in
            if state == .active { model.sceneIsActive(true) }
            if state == .background { model.sceneIsActive(false) }
        }
        .onChange(of: tab) { if $0 != .voice { model.cancelInput() } }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)) { notification in
            let code = (notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? NSNumber)?.uintValue
            if code == AVAudioSession.InterruptionType.began.rawValue { model.cancelInput() }
        }
        .sheet(item: $selected) { order in
            OrderDetails(order: order, palette: palette) { text in
                if await model.submit(text, orderId: order.id) { return nil }
                return model.banner.isEmpty ? "Не удалось отправить команду." : model.banner
            }
        }
        .sheet(isPresented: $showNotices) {
            NavigationStack {
                screen {
                    if let notices = model.state?.notifications, !notices.isEmpty {
                        ForEach(notices) { order in orderCard(order, recommended: true) }
                    } else {
                        Text("Уведомлений пока нет").foregroundStyle(.secondary)
                    }
                }
                .navigationTitle("Уведомления")
                .toolbar { Button("Готово") { showNotices = false } }
            }
        }
        .sheet(isPresented: $showDemand) {
            NavigationStack {
                List(model.state?.demand ?? []) { zone in
                    LabeledContent(zoneName(zone.zone), value: zone.orders.map { String($0) } ?? "—")
                }
                .navigationTitle("Спрос по зонам")
                .toolbar { Button("Готово") { showDemand = false } }
            }
        }
    }

    private func screen<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 12) {
                if !model.banner.isEmpty {
                    Text(model.banner)
                        .foregroundStyle(.red)
                        .accessibilityIdentifier("server.notice")
                }
                if model.state == nil {
                    if model.banner.isEmpty {
                        ProgressView("Открываем смену…")
                    } else {
                        Button("Повторить") { Task { await model.refresh() } }
                    }
                }
                content()
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
        }
        .background(palette.background)
        .refreshable { await model.refresh() }
    }

    private func summary(_ state: DriverState) -> some View {
        HStack(alignment: .center) {
            VStack(alignment: .leading, spacing: 3) {
                Text(state.stats.earnings.map(rubles) ?? "—").font(.system(.title2, design: .default, weight: .bold))
                Text("За смену · \(state.stats.completed) поездок").font(.caption).foregroundStyle(.secondary)
            }
            Spacer()
            Button {
                Task { await model.playback(state.playing ? "pause" : "play") }
            } label: {
                Label(state.playing ? "На линии" : "Запустить", systemImage: state.playing ? "pause.fill" : "play.fill")
                    .font(.subheadline.weight(.semibold))
                    .frame(minHeight: 44)
            }
            .accessibilityHint(state.playing ? "Поставить смену на паузу" : "Начать воспроизведение смены")
            .disabled(model.busy || state.progress >= 1)
            .padding(.horizontal, 10)
            .background(palette.soft, in: RoundedRectangle(cornerRadius: 10))
        }
        .padding(14)
        .background(palette.panel, in: RoundedRectangle(cornerRadius: 16))
    }

    private func orderCard(_ order: DriverOrder, recommended: Bool) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(rubles(order.price))
                    .font(.system(.largeTitle, design: .default, weight: .bold))
                    .monospacedDigit()
                Spacer()
                if recommended {
                    Text("Совет помощника").font(.caption.weight(.semibold))
                        .padding(.horizontal, 10).padding(.vertical, 6)
                        .foregroundStyle(palette.accent)
                        .background(palette.soft, in: Capsule())
                }
            }
            RouteText(order: order)
            HStack {
                Button(order.decision == nil ? "Принять" : "Решение записано") {
                    Task { await model.submit("Бери", orderId: order.id) }
                }
                .buttonStyle(DriverActionStyle(palette: palette))
                .disabled(model.busy || order.decision != nil)
                Button {
                    if showNotices {
                        showNotices = false
                        Task { @MainActor in
                            try? await Task.sleep(nanoseconds: 350_000_000)
                            selected = order
                        }
                    } else { selected = order }
                } label: {
                    Image(systemName: "chevron.right")
                        .frame(width: 48, height: 48)
                        .background(palette.background, in: RoundedRectangle(cornerRadius: 12))
                }
                .accessibilityLabel("Детали заказа")
            }
        }
        .padding(14)
        .background(palette.panel, in: RoundedRectangle(cornerRadius: 16))
    }

    private var assistant: some View {
        VStack(alignment: .leading, spacing: 14) {
            if !model.reply.isEmpty {
                Text(model.reply).font(.headline)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(14)
                    .background(palette.soft, in: RoundedRectangle(cornerRadius: 16))
            } else if let order = model.state?.recommendation {
                orderCard(order, recommended: true)
            }
            if !model.caption.isEmpty || !model.transcript.isEmpty {
                VStack(alignment: .leading, spacing: 4) {
                    Text(model.caption).font(.caption.weight(.semibold)).foregroundStyle(.secondary)
                    if !model.transcript.isEmpty {
                        Text(model.transcript)
                            .font(.title3.weight(.medium))
                            .accessibilityIdentifier("voice.transcript")
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(14)
                .background(palette.panel, in: RoundedRectangle(cornerRadius: 14))
            }
            VStack(spacing: 10) {
                Button { model.toggleRecording() } label: {
                    Image(systemName: model.voiceState == .recording ? "stop.fill" : "mic.fill")
                        .font(.system(size: 27, weight: .semibold))
                        .frame(width: 76, height: 76)
                        .foregroundStyle(palette.onAccent)
                        .background(palette.accent, in: Circle())
                }
                .accessibilityLabel(model.voiceState == .recording ? "Остановить запись" : "Микрофон")
                .accessibilityIdentifier("voice.microphone")
                Text(model.voiceState == .reply ? "Помощник отвечает" : "Нажмите, чтобы говорить")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 28)
        }
        .disabled(model.state == nil)
    }
}

private struct OrderDetails: View {
    let order: DriverOrder
    let palette: Palette
    let submit: (String) async -> String?
    @Environment(\.dismiss) private var dismiss
    @State private var bid = ""
    @State private var editingBid = false
    @State private var sending = false
    @State private var problem = ""

    private var validAmount: Int? {
        guard let value = Int(bid), (1...100_000).contains(value) else { return nil }
        return value
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Text(rubles(order.price)).font(.system(.largeTitle, design: .default, weight: .bold))
                    RouteText(order: order)
                    if !problem.isEmpty { Text(problem).foregroundStyle(.red) }
                    if !order.reasons.isEmpty {
                        Text(order.reasons.joined(separator: " · ")).foregroundStyle(.secondary)
                    }
                    if let map = OrderMap(order) { map.frame(height: 190).clipShape(RoundedRectangle(cornerRadius: 14)) }
                    if let proposed = order.bid {
                        LabeledContent("Рекомендация", value: rubles(proposed))
                            .padding(14).background(palette.soft, in: RoundedRectangle(cornerRadius: 12))
                    }
                    if editingBid {
                        TextField("Сумма ставки", text: $bid).keyboardType(.numberPad)
                            .font(.title2.weight(.bold))
                            .padding(12).background(palette.panel, in: RoundedRectangle(cornerRadius: 12))
                        Button("Записать ставку") {
                            guard let amount = validAmount else { return }
                            send("Ставь \(amount)")
                        }
                        .buttonStyle(DriverActionStyle(palette: palette))
                        .disabled(validAmount == nil || sending)
                    } else if order.decision == nil {
                        Button("Принять за \(rubles(order.price))") { send("Бери") }
                            .buttonStyle(DriverActionStyle(palette: palette))
                            .disabled(sending)
                        Button("Своя ставка") {
                            bid = String(order.bid ?? order.price)
                            editingBid = true
                        }
                        .buttonStyle(.bordered)
                        .frame(maxWidth: .infinity)
                    }
                }
                .padding(18)
            }
            .background(palette.background)
            .navigationTitle(editingBid ? "Ставка" : "Детали заказа")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("Закрыть") { dismiss() } }
        }
    }

    private func send(_ text: String) {
        sending = true
        Task {
            problem = await submit(text) ?? ""
            sending = false
            if problem.isEmpty { dismiss() }
        }
    }
}

private struct RouteText: View {
    let order: DriverOrder
    var body: some View {
        VStack(alignment: .leading, spacing: 5) {
            Label(zoneName(order.fromZone), systemImage: "circle.fill")
            Label(zoneName(order.toZone), systemImage: "mappin")
            if let meters = order.pickupM {
                Text("\((Double(meters) / 1000).formatted(.number.precision(.fractionLength(0...1)).locale(russian))) км до подачи")
                    .font(.footnote).foregroundStyle(.secondary)
            }
        }
    }
}

private struct OrderMap: View {
    struct Stop: Identifiable {
        let id: String
        let point: CLLocationCoordinate2D
    }
    private let stops: [Stop]
    @State private var region: MKCoordinateRegion

    init?(_ order: DriverOrder) {
        func stop(_ title: String, _ lat: Double?, _ lon: Double?) -> Stop? {
            guard let lat, let lon else { return nil }
            let point = CLLocationCoordinate2D(latitude: lat, longitude: lon)
            return CLLocationCoordinate2DIsValid(point) ? Stop(id: title, point: point) : nil
        }
        let points = [
            stop("Подача", order.pickupLat, order.pickupLon),
            stop("Назначение", order.destinationLat, order.destinationLon)
        ].compactMap { $0 }
        guard let first = points.first?.point, let last = points.last?.point else { return nil }
        stops = points
        let center = CLLocationCoordinate2D(latitude: (first.latitude + last.latitude) / 2, longitude: (first.longitude + last.longitude) / 2)
        let span = MKCoordinateSpan(latitudeDelta: max(0.012, abs(last.latitude - first.latitude) * 1.5),
                                    longitudeDelta: max(0.016, abs(last.longitude - first.longitude) * 1.5))
        _region = State(initialValue: MKCoordinateRegion(center: center, span: span))
    }

    var body: some View {
        Map(coordinateRegion: $region, annotationItems: stops) { stop in
            MapMarker(coordinate: stop.point, tint: .green)
        }
        .accessibilityLabel("Точки заказа на карте")
    }
}

@MainActor
private struct DriverSettings: View {
    @ObservedObject var model: DriverModel
    @State private var fare = ""
    @State private var pickup = ""

    var body: some View {
        Form {
            if !model.banner.isEmpty { Text(model.banner).foregroundStyle(.red) }
            Section("Помощник") {
                Toggle("Озвучивать ответы", isOn: $model.sound)
                LabeledContent("Язык", value: "Русский")
            }
            if model.state != nil {
                Section("Заказы") {
                    TextField("Минимальная цена, ₽", text: $fare).keyboardType(.numberPad)
                    TextField("До подачи, км", text: $pickup).keyboardType(.decimalPad)
                    Button("Сохранить фильтры") {
                        Task {
                            let distance = Double(pickup.replacingOccurrences(of: ",", with: "."))
                            await model.saveProfile(Int(fare) ?? 0, distance)
                        }
                    }
                    .disabled(model.busy || (!fare.isEmpty && Int(fare) == nil)
                              || (!pickup.isEmpty && Double(pickup.replacingOccurrences(of: ",", with: ".")) == nil))
                }
                Section("Смена") {
                    Button("Начать заново") { Task { await model.playback("restart") } }
                }
            }
        }
        .onAppear {
            fare = model.state?.profile.minFare.map { String($0) } ?? ""
            pickup = model.state?.profile.maxPickupKm.map { $0.formatted(.number.locale(russian)) } ?? ""
        }
    }
}

private struct Palette {
    let dark: Bool
    var accent: Color { dark ? Color(red: 0.54, green: 0.89, blue: 0.69) : Color(red: 0.07, green: 0.38, blue: 0.25) }
    var onAccent: Color { dark ? Color(red: 0.05, green: 0.16, blue: 0.1) : .white }
    var soft: Color { dark ? Color(red: 0.14, green: 0.27, blue: 0.2) : Color(red: 0.88, green: 0.96, blue: 0.91) }
    var panel: Color { dark ? Color(red: 0.10, green: 0.14, blue: 0.11) : .white }
    var background: Color { dark ? Color(red: 0.06, green: 0.09, blue: 0.07) : Color(red: 0.94, green: 0.96, blue: 0.94) }
}

private struct DriverActionStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    let palette: Palette
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.body.weight(.semibold))
            .frame(maxWidth: .infinity, minHeight: 48)
            .foregroundStyle(palette.onAccent)
            .background(palette.accent.opacity(enabled ? (configuration.isPressed ? 0.8 : 1) : 0.45),
                        in: RoundedRectangle(cornerRadius: 12))
    }
}

private let russian = Locale(identifier: "ru_RU")
private func rubles(_ value: Int) -> String { value.formatted(.number.locale(russian)) + " ₽" }
private func zoneName(_ value: String?) -> String { value.map { "Зона " + $0 } ?? "Зона не указана" }
